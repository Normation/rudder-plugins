package com.normation.plugins.scaleoutrelay

import com.normation.errors.*
import com.normation.eventlog.EventActor
import com.normation.eventlog.ModificationId
import com.normation.inventory.domain.NodeId
import com.normation.rudder.domain.nodes.NodeKind
import com.normation.rudder.domain.policies.ActiveTechniqueId
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.facts.nodes.CoreNodeFactRepository
import com.normation.rudder.rest.RestTestSetUp
import com.normation.rudder.services.servers.PolicyServerConfigurationObjects
import com.normation.rudder.services.servers.PolicyServerManagementService
import com.normation.rudder.services.servers.PolicyServers
import com.normation.rudder.services.servers.PolicyServersUpdateCommand
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.QueryContext
import com.softwaremill.quicklens.*
import org.junit.runner.RunWith
import zio.*
import zio.syntax.*
import zio.test.*
import zio.test.junit.ZTestJUnitRunner

object ScaleOutRelayServiceTest {
  // steps that can fail on demand
  enum Step {
    case SaveNode, AddServer, DeleteObjects
  }
}

/*
 * The kind of a node and the system objects of a relay must always agree. When a step fails, calling the same action again
 * completes it.
 */
@RunWith(classOf[ZTestJUnitRunner])
class ScaleOutRelayServiceTest extends ZIOSpecDefault {
  import ScaleOutRelayServiceTest.Step

  val restTestSetUp = RestTestSetUp.newEnv
  val nodeId: NodeId = NodeId("node1")

  given ChangeContext = ChangeContext.newForRudder()
  given QueryContext  = QueryContext.systemQC

  class Rudder(repo: CoreNodeFactRepository, failing: Ref[Set[Step]]) {
    val mock = new MockServices(restTestSetUp)

    private val policyServers = new PolicyServerManagementService {
      export mock.policyServerManagementService.getPolicyServers

      // the last step of a promotion
      override def updatePolicyServers(
          commands: List[PolicyServersUpdateCommand],
          modId:    ModificationId,
          actor:    EventActor
      ): IOResult[PolicyServers] = {
        failWhen(failing, Step.AddServer) *> mock.policyServerManagementService.updatePolicyServers(commands, modId, actor)
      }

      override def deleteRelaySystemObjects(policyServerId: NodeId)(implicit cc: ChangeContext): IOResult[Unit] = {
        failWhen(failing, Step.DeleteObjects) *> mock.policyServerManagementService.deleteRelaySystemObjects(policyServerId)
      }
    }

    private val service = mock.relayService(repo, policyServers)

    def promote(failures: Step*): UIO[Either[RudderError, Unit]] = {
      failing.set(failures.toSet) *> service.promoteNodeToRelay(nodeId).either
    }

    def demote(failures: Step*): UIO[Either[RudderError, Unit]] = {
      failing.set(failures.toSet) *> service.demoteRelayToNode(nodeId).either
    }

    // kind of the node, and number of system objects of the relay: rules, directives, groups, targets, policy servers
    def state: IOResult[(NodeKind, List[Int])] = for {
      n <- repo.get(nodeId).notOptional("node must still exist")
      r <- mock.ruleRepo.getAll(includeSystem = true)
      d <- mock.directiveRepo.getFullDirectiveLibrary()
      g <- mock.groupRepo.getFullGroupLibrary()
      s <- mock.policyServerManagementService.getPolicyServers()
    } yield {
      val objects    = PolicyServerConfigurationObjects.getConfigurationObject(nodeId)
      val directives = objects.directives.values.map(_.id).toSet
      (
        n.rudderSettings.kind,
        List(
          r.count(x => objects.rules.exists(_.id == x.id)),
          d.allDirectives.keys.count(directives.contains),
          g.allGroups.keys.count(x => objects.groups.exists(_.id == x)),
          g.allTargets.keys.count(objects.targets.contains),
          s.relays.count(_.id == nodeId)
        )
      )
    }
  }

  def failWhen(failing: Ref[Set[Step]], step: Step): IOResult[Unit] = {
    failing.get.flatMap(x => ZIO.when(x.contains(step))(Inconsistency(s"${step} failed").fail).unit)
  }

  def makeRudder: IOResult[Rudder] = for {
    node    <- restTestSetUp.mockNodes.nodeFactStorage.getAccepted(nodeId).notOptional("node must exist for the test")
    failing <- Ref.make(Set.empty[Step])
    repo    <- CoreNodeFactRepository.makeNoop(
                 Map[NodeId, CoreNodeFact](nodeId -> node.toCore),
                 savePreChecks = Chunk(_ => failWhen(failing, Step.SaveNode))
               )
  } yield new Rudder(repo, failing)

  val simpleNode: (NodeKind, List[Int]) = (NodeKind.Node, List(0, 0, 0, 0, 0))
  val relay:      (NodeKind, List[Int]) = (NodeKind.Relay, List(2, 4, 1, 1, 1))

  def failedOn(res: Either[RudderError, Unit], step: Step): Boolean = res.left.exists(_.fullMsg.contains(s"${step} failed"))

  override def spec: Spec[TestEnvironment & Scope, Any] = {
    suite("Promotion and demotion")(
      test("create then delete all the system objects, and add the relay only once to policy servers") {
        for {
          rudder <- makeRudder
          _      <- rudder.promote().absolve
          state1 <- rudder.state
          _      <- rudder.promote().absolve
          state2 <- rudder.state
          _      <- rudder.demote().absolve
          state3 <- rudder.state
          _      <- rudder.promote().absolve
          state4 <- rudder.state
        } yield assertTrue(state1 == relay, state2 == relay, state3 == simpleNode, state4 == relay)
      },
      test("change nothing when the node can't be saved") {
        for {
          rudder <- makeRudder
          res1   <- rudder.promote(Step.SaveNode)
          state1 <- rudder.state
          _      <- rudder.promote().absolve
          res2   <- rudder.demote(Step.SaveNode)
          state2 <- rudder.state
        } yield assertTrue(
          failedOn(res1, Step.SaveNode),
          state1 == simpleNode,
          failedOn(res2, Step.SaveNode),
          state2 == relay
        )
      },
      test("revert a promotion that fails") {
        for {
          rudder <- makeRudder
          res    <- rudder.promote(Step.AddServer)
          state  <- rudder.state
          logs   <- rudder.mock.loggedKinds.get
        } yield assertTrue(failedOn(res, Step.AddServer), state == simpleNode, logs == List(NodeKind.Relay, NodeKind.Node))
      },
      test("complete a promotion that failed and was not reverted, when called again") {
        for {
          rudder <- makeRudder
          res    <- rudder.promote(Step.AddServer, Step.DeleteObjects)
          state1 <- rudder.state
          _      <- rudder.promote().absolve
          state2 <- rudder.state
        } yield assertTrue(failedOn(res, Step.AddServer), state1 == (NodeKind.Node, List(2, 4, 1, 1, 0)), state2 == relay)
      },
      test("complete a demotion that failed, when called again") {
        for {
          rudder <- makeRudder
          _      <- rudder.promote().absolve
          res    <- rudder.demote(Step.DeleteObjects)
          state1 <- rudder.state
          _      <- rudder.demote().absolve
          state2 <- rudder.state
          logs   <- rudder.mock.loggedKinds.get
        } yield assertTrue(
          failedOn(res, Step.DeleteObjects),
          state1 == (NodeKind.Node, List(2, 4, 1, 1, 1)),
          state2 == simpleNode,
          logs == List(NodeKind.Relay, NodeKind.Node)
        )
      },
      test("keep the directives of an existing relay when its promotion is called again") {
        val (technique, directive) = PolicyServerConfigurationObjects.directiveServerCommon(nodeId)
        val changed                = directive.modify(_.shortDescription).setTo("changed")
        val cc                     = summon[ChangeContext]
        for {
          rudder <- makeRudder
          _      <- rudder.promote().absolve
          _      <- rudder.mock.directiveRepo
                      .saveSystemDirective(ActiveTechniqueId(technique.value), changed, cc.modId, cc.actor, None)
          _      <- rudder.promote().absolve
          found  <- rudder.mock.directiveRepo.getDirective(directive.id.uid)
        } yield assertTrue(found.map(_.shortDescription) == Some("changed"))
      },
      test("not demote an existing relay when its promotion is called again and fails") {
        for {
          rudder <- makeRudder
          _      <- rudder.promote().absolve
          res    <- rudder.promote(Step.AddServer)
          state  <- rudder.state
        } yield assertTrue(failedOn(res, Step.AddServer), state == relay)
      }
    ) @@ TestAspect.sequential
  }
}
