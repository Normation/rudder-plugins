package com.normation.plugins.scaleoutrelay

import com.normation.errors.*
import com.normation.eventlog.EventActor
import com.normation.eventlog.EventLog
import com.normation.eventlog.EventLogFilter
import com.normation.eventlog.EventLogRequest
import com.normation.eventlog.ModificationId
import com.normation.rudder.MockDirectives
import com.normation.rudder.MockNodeGroups
import com.normation.rudder.MockRules
import com.normation.rudder.domain.nodes.*
import com.normation.rudder.domain.workflows.ChangeRequestId
import com.normation.rudder.facts.nodes.MockLdapFactStorage
import com.normation.rudder.facts.nodes.NodeFactRepository
import com.normation.rudder.repository.EventLogRepository
import com.normation.rudder.rest.RestTestSetUp
import com.normation.rudder.services.eventlog.EventLogFactory
import com.normation.rudder.services.servers.PolicyServerManagementService
import com.normation.rudder.services.servers.PolicyServerManagementServiceImpl
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.QueryContext
import com.normation.zio.UnsafeRun
import doobie.Fragment
import zio.Ref

/*
 * In-memory repositories, with the real management of policy servers on top of them
 */
class MockServices(restTestSetUp: RestTestSetUp) {

  val directiveRepo = new MockDirectives(restTestSetUp.mockTechniques, restTestSetUp.mockTenants).directiveRepo
  val ruleRepo      = new MockRules(restTestSetUp.mockTenants).ruleRepo
  val groupRepo     = new MockNodeGroups(restTestSetUp.mockNodes, restTestSetUp.mockParameters, restTestSetUp.mockTenants).groupsRepo

  groupRepo
    .addGroupCategoryToCategory(
      NodeGroupCategory(NodeGroupCategoryId("SystemGroups"), "SystemGroups", "", Nil, Nil, isSystem = true, security = None),
      NodeGroupCategoryId("GroupRoot")
    )(using ChangeContext.newForRudder())
    .runNow

  val policyServerManagementService: PolicyServerManagementService = {
    val ldap = new MockLdapFactStorage()
    new PolicyServerManagementServiceImpl(
      ldap.ldap,
      ldap.rudderDit,
      eventLogRepo,
      groupRepo,
      groupRepo,
      directiveRepo,
      ruleRepo,
      ruleRepo
    )
  }

  def relayService(nodes: NodeFactRepository, policyServers: PolicyServerManagementService): ScaleOutRelayService = {
    new ScaleOutRelayService(
      groupRepo,
      groupRepo,
      nodes,
      directiveRepo,
      directiveRepo,
      ruleRepo,
      ruleRepo,
      policyServers,
      eventLogRepo
    )
  }

  // kind logged for each promotion and demotion, in order
  val loggedKinds: Ref[List[NodeKind]] = Ref.make(List.empty[NodeKind]).runNow

  object eventLogRepo extends EventLogRepository {

    override def savePromoteToRelay(
        modId:        ModificationId,
        principal:    EventActor,
        promotedNode: NodeInfo,
        reason:       Option[String]
    ): IOResult[EventLog] = {
      loggedKinds.update(_ :+ NodeKind.Relay).as(null)
    }

    override def saveDemoteToNode(
        modId:        ModificationId,
        principal:    EventActor,
        demotedRelay: NodeInfo,
        reason:       Option[String]
    ): IOResult[EventLog] = {
      loggedKinds.update(_ :+ NodeKind.Node).as(null)
    }

    override def eventLogFactory: EventLogFactory = ???
    override def getLastEventByChangeRequest(
        xpath:           String,
        eventTypeFilter: List[EventLogFilter]
    ): IOResult[Map[ChangeRequestId, EventLog]] = ???
    override def saveEventLog(modId: ModificationId, eventLog: EventLog): IOResult[EventLog] = ???
    override def getEventLogByCriteria(
        criteria:       Option[Fragment],
        limit:          Option[Int] = None,
        orderBy:        List[Fragment] = Nil,
        extendedFilter: Option[Fragment] = None
    ): IOResult[Seq[EventLog]] = ???
    override def getEventLogByCriteria(filter: Option[EventLogRequest])(implicit qc: QueryContext): IOResult[Seq[EventLog]] = ???
    override def getEventLogById(id:      Long)(implicit qc:                    QueryContext): IOResult[EventLog] = ???
    override def getEventLogCount(filter: Option[EventLogRequest])(implicit qc: QueryContext): IOResult[Long]     = ???
    override def getEventLogByChangeRequest(
        changeRequest:   ChangeRequestId,
        xpath:           String,
        optLimit:        Option[Int],
        orderBy:         Option[String],
        eventTypeFilter: List[EventLogFilter]
    ): IOResult[Vector[EventLog]] = ???
    override def getEventLogWithChangeRequest(id: Int)(implicit
        qc: QueryContext
    ): IOResult[Option[(EventLog, Option[ChangeRequestId])]] = ???
  }
}
