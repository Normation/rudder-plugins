package com.normation.plugins.scaleoutrelay

import com.normation.errors.*
import com.normation.inventory.domain.NodeId
import com.normation.rudder.domain.nodes.NodeKind
import com.normation.rudder.domain.policies.RuleId
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.facts.nodes.CoreNodeFactRepository
import com.normation.rudder.rest.RestTestSetUp
import com.normation.rudder.services.servers.PolicyServerConfigurationObjects
import com.normation.rudder.services.servers.PolicyServerManagementService
import com.normation.rudder.services.servers.PolicyServers
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.QueryContext
import org.junit.runner.RunWith
import zio.*
import zio.syntax.*
import zio.test.*
import zio.test.junit.ZTestJUnitRunner

/*
 * The kind of a node and the system rules of a relay must always agree, even when a step of the change fails.
 */
@RunWith(classOf[ZTestJUnitRunner])
class ScaleOutRelayServiceTest extends ZIOSpecDefault {
  val restTestSetUp = RestTestSetUp.newEnv
  val nodeId: NodeId      = NodeId("node1")
  val rules:  Set[RuleId] = PolicyServerConfigurationObjects.getConfigurationObject(nodeId).rules.map(_.id).toSet

  given ChangeContext = ChangeContext.newForRudder()
  given QueryContext  = QueryContext.systemQC

  // the policy server list is written after the system objects
  class FailingPolicyServerManagementService(service: PolicyServerManagementService) extends PolicyServerManagementService {
    export service.deleteRelaySystemObjects
    export service.getPolicyServers
    export service.updatePolicyServers
    override def savePolicyServers(policyServers: PolicyServers): IOResult[PolicyServers] = {
      Inconsistency("policy servers are refused").fail
    }
  }

  case class Rudder(repo: CoreNodeFactRepository, refused: Ref[Boolean]) {
    val mockServices = new MockServices(Map.empty)

    def service(policyServers: PolicyServerManagementService): ScaleOutRelayService = new ScaleOutRelayService(
      mockServices.woLDAPNodeGroupRepository,
      repo,
      restTestSetUp.mockDirectives.directiveRepo,
      restTestSetUp.mockRules.ruleRepo,
      policyServers,
      mockServices.eventLogRepo
    )

    // kind of the node and number of system rules of the relay
    def state: IOResult[(NodeKind, Int)] = for {
      n <- repo.get(nodeId).notOptional("node must still exist")
      r <- restTestSetUp.mockRules.ruleRepo.getAll(includeSystem = true)
    } yield (n.rudderSettings.kind, r.count(x => rules.contains(x.id)))
  }

  // the repository refuses to save nodes when `refused` is true
  def makeRudder: IOResult[Rudder] = for {
    node    <- restTestSetUp.mockNodes.nodeFactStorage.getAccepted(nodeId).notOptional("node must exist for the test")
    refused <- Ref.make(false)
    repo    <- CoreNodeFactRepository.makeNoop(
                 Map[NodeId, CoreNodeFact](nodeId -> node.toCore),
                 savePreChecks = Chunk(_ => ZIO.whenZIO(refused.get)(Inconsistency("save is refused").fail).unit)
               )
  } yield Rudder(repo, refused)

  override def spec: Spec[TestEnvironment & Scope, Any] = {
    suite("Promotion and demotion")(
      test("change nothing when the node can't be saved") {
        for {
          rudder    <- makeRudder
          service    = rudder.service(rudder.mockServices.policyServerManagementService)
          _         <- rudder.refused.set(true)
          promoteKo <- service.promoteNodeToRelay(nodeId).either
          state1    <- rudder.state
          _         <- rudder.refused.set(false) *> service.promoteNodeToRelay(nodeId)
          state2    <- rudder.state
          _         <- rudder.refused.set(true)
          demoteKo  <- service.demoteRelayToNode(nodeId).either
          state3    <- rudder.state
          _         <- rudder.refused.set(false) *> service.demoteRelayToNode(nodeId)
          state4    <- rudder.state
        } yield assertTrue(
          promoteKo.left.exists(_.fullMsg.contains("save is refused")),
          state1 == (NodeKind.Node, 0),
          state2 == (NodeKind.Relay, rules.size),
          demoteKo.left.exists(_.fullMsg.contains("save is refused")),
          state3 == (NodeKind.Relay, rules.size),
          state4 == (NodeKind.Node, 0)
        )
      },
      test("revert the promotion when the last change fails") {
        for {
          rudder <- makeRudder
          service = rudder.service(new FailingPolicyServerManagementService(rudder.mockServices.policyServerManagementService))
          res    <- service.promoteNodeToRelay(nodeId).either
          state  <- rudder.state
        } yield assertTrue(
          res.left.exists(_.fullMsg.contains("policy servers are refused")),
          state == (NodeKind.Node, 0)
        )
      }
    ) @@ TestAspect.sequential
  }
}
