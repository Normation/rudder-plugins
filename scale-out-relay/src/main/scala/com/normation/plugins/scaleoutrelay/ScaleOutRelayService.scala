package com.normation.plugins.scaleoutrelay

import com.normation.errors.*
import com.normation.inventory.domain.NodeId
import com.normation.rudder.domain.nodes.NodeGroupCategoryId
import com.normation.rudder.domain.nodes.NodeKind
import com.normation.rudder.domain.policies.*
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.facts.nodes.NodeFactChangeEvent
import com.normation.rudder.facts.nodes.NodeFactRepository
import com.normation.rudder.facts.nodes.SelectNodeStatus
import com.normation.rudder.repository.EventLogRepository
import com.normation.rudder.repository.WoDirectiveRepository
import com.normation.rudder.repository.WoNodeGroupRepository
import com.normation.rudder.repository.WoRuleRepository
import com.normation.rudder.services.servers.PolicyServer
import com.normation.rudder.services.servers.PolicyServerConfigurationObjects
import com.normation.rudder.services.servers.PolicyServerManagementService
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.QueryContext
import zio.*
import zio.syntax.*

class ScaleOutRelayService(
    woLDAPNodeGroupRepository:     WoNodeGroupRepository,
    nodeFactRepository:            NodeFactRepository,
    woDirectiveRepository:         WoDirectiveRepository,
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
      _        <- ZIO.when(!nodeInfo.rudderSettings.isPolicyServer) {
                    createRelayFromNode(nodeInfo)
                  }
      _        <- ScaleOutRelayLoggerPure.debug(s"End of promoting node '${nodeId.value}' to relay")
    } yield () // policy generation will be started if needed by NodeFact event handler
  }

  private[scaleoutrelay] def createRelayFromNode(
      nodeInfo: CoreNodeFact
  )(implicit cc: ChangeContext): IOResult[Unit] = {

    val objects = PolicyServerConfigurationObjects.getConfigurationObject(nodeInfo.id)

    def createSystemObjects(relay: CoreNodeFact): IOResult[Unit] = {
      for {
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new special targets")
        _ <-
          ZIO.foreach(objects.targets)(t => woLDAPNodeGroupRepository.createPolicyServerTarget(t))
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new system groups")
        _ <- ZIO.foreach(objects.groups)(g => woLDAPNodeGroupRepository.create(g, NodeGroupCategoryId(SYSTEM_GROUPS)))
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new system directives")
        _ <- ZIO.foreach(objects.directives.toList) {
               case (t, d) =>
                 woDirectiveRepository.saveSystemDirective(ActiveTechniqueId(t.value), d, cc.modId, cc.actor, cc.message)
             }
        _ <- ScaleOutRelayLoggerPure.trace(s"[promote ${relay.id.value}] create new system rules")
        _ <- ZIO.foreach(objects.rules)(r => woRuleRepository.create(r, cc.modId, cc.actor, cc.message))

        // save the relay in the rudder_policy_servers entry in LDAP
        existingPolicyServers <- policyServerManagementService.getPolicyServers()
        newPolicyServers       = existingPolicyServers.copy(relays = PolicyServer(relay.id, Nil) :: existingPolicyServers.relays)
        _                     <- policyServerManagementService.savePolicyServers(newPolicyServers)

        _ <- actionLogger.savePromoteToRelay(cc.modId, cc.actor, relay.toNodeInfo, cc.message)
      } yield {}
    }

    val promote = nodeFactRepository.changeKind(nodeInfo.id, NodeKind.Relay)(createSystemObjects).unit

    promote.tap(_ => ScaleOutRelayLoggerPure.info(s"Successfully promoted node '${nodeInfo.id.value}' to relay")).catchAll {
      err =>
        val msg = s"Promote node ${nodeInfo.id.value} have failed. Change were reverted. Cause was: ${err.fullMsg}"
        (for {
          _ <- ScaleOutRelayLoggerPure.debug(s"[promote ${nodeInfo.id.value}] error, start reverting")
          _ <-
            demoteRelay(nodeInfo, objects)
              .tapError(err => {
                ScaleOutRelayLoggerPure.error(
                  s"Error when reverting node promotion, this may prevent from promoting node again, so you should likely delete stale groups, directives and rules from LDAP: ${err.fullMsg}"
                )
              })
              .ignore
          _ <- ScaleOutRelayLoggerPure.error(msg)
        } yield {}) *> Unexpected(msg).fail
    }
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
      _        <- if (nodeInfo.rudderSettings.isPolicyServer) {
                    val managedNodes = {
                      Set
                        .from(
                          nodes
                            .filter((_, nodeFact) => nodeFact.rudderSettings.policyServerId == nodeId)
                            .keySet
                        )
                        .excl(nodeId) // node is managed by itself
                    }

                    if (managedNodes.isEmpty) {
                      val configObjects = PolicyServerConfigurationObjects.getConfigurationObject(nodeInfo.id)
                      demoteRelay(nodeInfo, configObjects).unit *>
                      actionLogger.saveDemoteToNode(cc.modId, cc.actor, nodeInfo.toNodeInfo, cc.message)
                    } else {
                      val targets = managedNodes.map(n => s"'${n.value}'").mkString(", ")
                      val errMsg  = s"Relay '${nodeId.value}' cannot be demoted to simple node " +
                        s"because it is the policy server of the following nodes : \n" +
                        s"${targets} \n" +
                        s"These nodes must be assigned to a different policy server before relay '${nodeId.value}' can be demoted."

                      ScaleOutRelayLoggerPure.debug(errMsg) *>
                      Inconsistency(errMsg).fail

                    }

                  } else {
                    ScaleOutRelayLoggerPure.debug(s"Node '${nodeId.value}' is already a simple node, nothing to do.") *>
                    ZIO.unit
                  }
      _        <- ScaleOutRelayLoggerPure.debug(s"End of demoting relay '${nodeId.value}' to node")
    } yield () // policy generation will be started if needed by NodeFact event handler

  }

  private[scaleoutrelay] def demoteRelay(
      newInfo: CoreNodeFact,
      objects: PolicyServerConfigurationObjects
  )(implicit cc: ChangeContext): IOResult[Unit] = {
    val targets    = objects.targets.map(t => {
      woLDAPNodeGroupRepository
        .deletePolicyServerTarget(t)
        .chainError(s"Demote relay failed: removing policy server target  for node '${newInfo.id.value}' failed")
        .unit
    })
    val groups     = objects.groups.map(g => {
      woLDAPNodeGroupRepository
        .delete(g.id)
        .chainError(s"Demote relay failed: removing node group '${g.id.serialize}' failed")
        .unit
    })
    val directives = objects.directives.toList.map(d => {
      woDirectiveRepository
        .deleteSystemDirective(d._2.id.uid, cc.modId, cc.actor, cc.message)
        .chainError(s"Demote relay failed: removing directive '${d._2.id.debugString}' failed")
        .unit
    })
    val rules      = objects.rules.map(r => {
      woRuleRepository
        .deleteSystemRule(r.id, cc.modId, cc.actor, cc.message)
        .tapError { err =>
          ScaleOutRelayLoggerPure.info(s"Trying to remove residual object rule ${r.id.serialize}: ${err.fullMsg}")
        }
        .ignore
    })

    // system objects are deleted before the policy generation that the change triggers, see https://issues.rudder.io/issues/28617
    nodeFactRepository
      .changeKind(newInfo.id, NodeKind.Node)(_ => (targets ::: groups ::: directives ::: rules).accumulate(identity).unit)
      .chainError(s"Demote relay failed for node '${newInfo.id.value}'")
      .flatMap(_.event match {
        // the promotion to revert was refused before any change
        case _: NodeFactChangeEvent.Noop => ScaleOutRelayLoggerPure.debug(s"Node '${newInfo.id.value}' is already a simple node")
        case _ =>
          ScaleOutRelayLoggerPure.info(s"Successfully demoted node '${newInfo.id.value}' from relay to simple node")
      })
  }
}
