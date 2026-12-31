package com.normation.plugins.scaleoutrelay

import com.normation.errors.*
import com.normation.inventory.domain.NodeId
import com.normation.rudder.domain.nodes.NodeGroup
import com.normation.rudder.domain.nodes.NodeGroupCategoryId
import com.normation.rudder.domain.nodes.NodeKind
import com.normation.rudder.domain.policies.*
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.facts.nodes.NodeFactRepository
import com.normation.rudder.facts.nodes.SelectNodeStatus
import com.normation.rudder.repository.EventLogRepository
import com.normation.rudder.repository.RoDirectiveRepository
import com.normation.rudder.repository.RoNodeGroupRepository
import com.normation.rudder.repository.RoRuleRepository
import com.normation.rudder.repository.WoDirectiveRepository
import com.normation.rudder.repository.WoNodeGroupRepository
import com.normation.rudder.repository.WoRuleRepository
import com.normation.rudder.services.servers.PolicyServer
import com.normation.rudder.services.servers.PolicyServerConfigurationObjects
import com.normation.rudder.services.servers.PolicyServerManagementService
import com.normation.rudder.services.servers.PolicyServersUpdateCommand
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.QueryContext
import zio.*
import zio.syntax.*

class ScaleOutRelayService(
    roNodeGroupRepository:         RoNodeGroupRepository,
    woLDAPNodeGroupRepository:     WoNodeGroupRepository,
    nodeFactRepository:            NodeFactRepository,
    roDirectiveRepository:         RoDirectiveRepository,
    woDirectiveRepository:         WoDirectiveRepository,
    roRuleRepository:              RoRuleRepository,
    woRuleRepository:              WoRuleRepository,
    policyServerManagementService: PolicyServerManagementService,
    actionLogger:                  EventLogRepository
) {
  val SYSTEM_GROUPS = "SystemGroups"

  def promoteNodeToRelay(nodeId: NodeId)(implicit cc: ChangeContext): IOResult[Unit] = {
    implicit val qr: QueryContext = cc.toQC

    for {
      _        <- ScaleOutRelayLoggerPure.debug(s"Start of promoting node '${nodeId.value}' to relay")
      nodeInfo <- nodeFactRepository
                    .get(nodeId)(using qr, SelectNodeStatus.Accepted)
                    .notOptional(s"Node with UUID ${nodeId.value} is missing and can not be upgraded to relay")
      _        <- createRelayFromNode(nodeInfo)
      _        <- ScaleOutRelayLoggerPure.debug(s"End of promoting node '${nodeId.value}' to relay")
    } yield () // policy generation will be started if needed by NodeFact event handler
  }

  /*
   * Set the kind of the node, and create the system objects of a relay that don't exist yet. On a relay, it completes a
   * previous promotion that failed.
   */
  private[scaleoutrelay] def createRelayFromNode(
      nodeInfo: CoreNodeFact
  )(implicit cc: ChangeContext): IOResult[Unit] = {

    val objects   = PolicyServerConfigurationObjects.getConfigurationObject(nodeInfo.id)
    val wasSimple = !nodeInfo.rudderSettings.isPolicyServer

    // an existing group, directive or rule is kept as it is
    def createIfMissing(existing: IOResult[Option[Any]])(create: IOResult[Any]): IOResult[Unit] = {
      existing.flatMap(x => ZIO.when(x.isEmpty)(create)).unit
    }

    def createGroup(g: NodeGroup): IOResult[Unit] = {
      // we want to know if it exists for real, whatever the actor can see
      createIfMissing(roNodeGroupRepository.getNodeGroupOpt(g.id)(using QueryContext.systemQC))(
        woLDAPNodeGroupRepository.create(g, NodeGroupCategoryId(SYSTEM_GROUPS))
      )
    }

    def createDirective(id: ActiveTechniqueId, d: Directive): IOResult[Unit] = {
      createIfMissing(roDirectiveRepository.getDirective(d.id.uid))(
        woDirectiveRepository.saveSystemDirective(id, d, cc.modId, cc.actor, cc.message)
      )
    }

    def createRule(r: Rule): IOResult[Unit] = {
      createIfMissing(roRuleRepository.getOpt(r.id))(woRuleRepository.create(r, cc.modId, cc.actor, cc.message))
    }

    def createSystemObjects(relay: CoreNodeFact): IOResult[Unit] = {
      for {
        // the kind is already changed: log it now, so that it is logged even if a next step fails
        _ <- ZIO.when(wasSimple)(actionLogger.savePromoteToRelay(cc.modId, cc.actor, relay.toNodeInfo, cc.message))
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new special targets")
        _ <- ZIO.foreachDiscard(objects.targets)(t => woLDAPNodeGroupRepository.createPolicyServerTarget(t))
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new system groups")
        _ <- ZIO.foreachDiscard(objects.groups)(createGroup(_))
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new system directives")
        _ <- ZIO.foreachDiscard(objects.directives) { case (t, d) => createDirective(ActiveTechniqueId(t.value), d) }
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new system rules")
        _ <- ZIO.foreachDiscard(objects.rules)(createRule(_))
        _ <- policyServerManagementService.updatePolicyServers(
               PolicyServersUpdateCommand.Add(PolicyServer(relay.id, Nil)) :: Nil,
               cc.modId,
               cc.actor
             )
      } yield {}
    }

    def revert(relay: CoreNodeFact): UIO[Unit] = {
      demoteRelay(relay).foldZIO(
        err => {
          ScaleOutRelayLoggerPure.error(
            s"Error when reverting promotion of node '${nodeInfo.id.value}': promote it again to complete the change, " +
            s"or demote it to delete the remaining system objects. Cause was: ${err.fullMsg}"
          )
        },
        _ => ScaleOutRelayLoggerPure.info(s"Promotion of node '${nodeInfo.id.value}' was reverted")
      )
    }

    for {
      // what to revert: nothing for a node that was already a relay, other nodes may use it
      promoted <- Ref.make(Option.empty[CoreNodeFact])
      _        <- nodeFactRepository
                    .changeKind(nodeInfo.id, NodeKind.Relay)(relay =>
                      promoted.set(Option.when(wasSimple)(relay)) *> createSystemObjects(relay)
                    )
                    .tapError(_ => promoted.get.flatMap(ZIO.foreachDiscard(_)(revert)))
                    .chainError(s"Promotion of node '${nodeInfo.id.value}' to relay failed")
                    .tapError(err => ScaleOutRelayLoggerPure.error(err.fullMsg))
      _        <- ScaleOutRelayLoggerPure.info(s"Successfully promoted node '${nodeInfo.id.value}' to relay")
    } yield ()
  }

  def demoteRelayToNode(nodeId: NodeId)(implicit cc: ChangeContext): IOResult[Unit] = {
    implicit val qr: QueryContext = cc.toQC
    for {
      _        <- ScaleOutRelayLoggerPure.debug(s"Start of demoting relay '${nodeId.value}' to node")
      _        <- if (nodeId == NodeId("root")) {
                    Inconsistency("Demoting node with id 'root' to simple node is forbidden.").fail
                  } else ().succeed
      nodeInfo <- nodeFactRepository
                    .get(nodeId)
                    .notOptional(s"Relay with UUID ${nodeId.value} is missing and can not be demoted to node")
      nodes    <- nodeFactRepository.getAll()
      managed   = nodes.collect { case (id, n) if n.rudderSettings.policyServerId == nodeId && id != nodeId => id }.toList
      _        <- ZIO.when(managed.nonEmpty) {
                    val targets = managed.map(n => s"'${n.value}'").sorted.mkString(", ")
                    val errMsg  = s"Relay '${nodeId.value}' cannot be demoted to simple node " +
                      s"because it is the policy server of the following nodes : \n" +
                      s"${targets} \n" +
                      s"These nodes must be assigned to a different policy server before relay '${nodeId.value}' can be demoted."

                    ScaleOutRelayLoggerPure.debug(errMsg) *> Inconsistency(errMsg).fail
                  }
      // on a simple node, it deletes what remains of a previous demotion
      _        <- demoteRelay(nodeInfo)
      _        <- ScaleOutRelayLoggerPure.debug(s"End of demoting relay '${nodeId.value}' to node")
    } yield () // policy generation will be started if needed by NodeFact event handler

  }

  private[scaleoutrelay] def demoteRelay(node: CoreNodeFact)(implicit cc: ChangeContext): IOResult[Unit] = {
    val saveLog: IOResult[Unit] = {
      ZIO
        .when(node.rudderSettings.isPolicyServer)(actionLogger.saveDemoteToNode(cc.modId, cc.actor, node.toNodeInfo, cc.message))
        .unit
    }

    // The kind is already changed when these steps run: each one is done even if the other fails.
    // System objects are deleted before the policy generation that the change triggers, see https://issues.rudder.io/issues/28617
    nodeFactRepository
      .changeKind(node.id, NodeKind.Node)(_ => {
        List(saveLog, policyServerManagementService.deleteRelaySystemObjects(node.id)).accumulate(identity).unit
      })
      .chainError(s"Demote relay failed for node '${node.id.value}'")
      .tap(_ => ScaleOutRelayLoggerPure.info(s"Node '${node.id.value}' is now a simple node"))
      .unit
  }
}
