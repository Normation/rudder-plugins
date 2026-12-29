/*
 *************************************************************************************
 * Copyright 2016 Normation SAS
 *************************************************************************************
 *
 * This file is part of Rudder.
 *
 * Rudder is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * In accordance with the terms of section 7 (7. Additional Terms.) of
 * the GNU General Public License version 3, the copyright holders add
 * the following Additional permissions:
 * Notwithstanding to the terms of section 5 (5. Conveying Modified Source
 * Versions) and 6 (6. Conveying Non-Source Forms.) of the GNU General
 * Public License version 3, when you create a Related Module, this
 * Related Module is not considered as a part of the work and may be
 * distributed under the license agreement of your choice.
 * A "Related Module" means a set of sources files including their
 * documentation that, without modification of the Source Code, enables
 * supplementary functions or services in addition to those offered by
 * the Software.
 *
 * Rudder is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Rudder.  If not, see <http://www.gnu.org/licenses/>.

 *
 *************************************************************************************
 */

package com.normation.plugins.datasources

import com.normation.errors.*
import com.normation.inventory.domain.NodeId
import com.normation.rudder.domain.policies.GlobalPolicyMode
import com.normation.rudder.domain.properties.CompareProperties
import com.normation.rudder.domain.properties.NodeProperty
import com.normation.rudder.domain.properties.PropertyProvider
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.facts.nodes.NodeFactChangeEvent
import com.normation.rudder.facts.nodes.NodeFactRepository
import com.normation.rudder.services.policies.InterpolatedValueCompiler
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.QueryContext
import com.normation.rudder.tenants.SecurityTag
import com.normation.rudder.tenants.TenantReach
import zio.*
import zio.syntax.*

/*
 * This file contain the high level logic to update
 * datasources by name:
 * - get the datasource by name,
 * - get the list of nodes to update and their context,
 * - update all nodes
 * - (event logs are generated because we are just changing node properties,
 *   so same behavior)
 * - trigger a regeneration if there was at least one change
 */
trait QueryDataSourceService {

  /**
   * Here, we query the provided datasource and update
   * all the node with the correct logic.
   *
   * Another service is in charge to retrieve the datasource by
   * name, and correctly handle the case where the datasource was
   * deleted.
   */
  def queryAll(datasource: DataSource, cause: UpdateCause): IOResult[Set[NodeUpdateResult]]

  /**
   * A version that only query one node - do not use if you want to query several nodes
   */
  def queryOne(datasource: DataSource, nodeId: NodeId, cause: UpdateCause): IOResult[NodeUpdateResult]

  /*
   * We can delete a datasource on all nodes
   */
  def deleteAll(datasource: DataSourceId, cause: UpdateCause): IOResult[Set[NodeUpdateResult]]

  /*
   * Clear the datasource value on the nodes it reaches, or on one of them
   */
  def clearAll(datasource: DataSource, cause: UpdateCause): IOResult[Set[NodeUpdateResult]]

  def clearOne(datasource: DataSource, nodeId: NodeId, cause: UpdateCause): IOResult[NodeUpdateResult]

  /*
   * A node changed tenants: its value is cleared when the datasource does not reach it anymore, and it is
   * queried when the datasource now reaches it and runs on new nodes
   */
  def nodeTenantsChanged(
      datasource: DataSource,
      oldTag:     Option[SecurityTag],
      nodeId:     NodeId,
      cause:      UpdateCause
  ): IOResult[NodeUpdateResult]
}

object QueryService {

  /*
   * Utility method that handle updating a node with given property value
   * for given datasource
   */
  def updateNode(
      nodeInfo:          CoreNodeFact,
      repository:        NodeFactRepository,
      optProperty:       Option[NodeProperty],
      enforceSameOrigin: Boolean // for deletion, we want to be able to remove only prop set by datasource provider
  )(using cc: ChangeContext): IOResult[NodeUpdateResult] = {
    optProperty match {
      // on none, don't update anything, the life is wonderful (because 'none' means 'don't update')
      case None           => NodeUpdateResult.Unchanged(nodeInfo.id).succeed
      case Some(property) =>
        // look for the property value in the node to know if an update is needed.
        // If enforceSameOrigin is true, we only touch the property if it's default or datasource owned.
        nodeInfo.properties.find(_.name == property.name) match {
          case Some(p) if (p.value == property.value) => NodeUpdateResult.Unchanged(nodeInfo.id).succeed
          case Some(p)
              if (enforceSameOrigin && p.provider.getOrElse(PropertyProvider.defaultPropertyProvider) != property.provider
                .getOrElse(PropertyProvider.defaultPropertyProvider)) =>
            NodeUpdateResult.Unchanged(nodeInfo.id).succeed
          case _                                      =>
            for {
              newProps <- CompareProperties.updateProperties(nodeInfo.properties.toList, Some(property :: Nil)).toIO
              newNode   = nodeInfo.copy(properties = Chunk.fromIterable(newProps))
              res      <- repository
                            .save(newNode)
                            .chainError(
                              s"Cannot save value for node '${nodeInfo.id.value}' for property '${property.name}'"
                            )
            } yield {
              res.event match {
                case _: NodeFactChangeEvent.UpdatedPending | _: NodeFactChangeEvent.Updated =>
                  NodeUpdateResult.Updated(newNode.id)
                case _                                                                      =>
                  NodeUpdateResult.Unchanged(newNode.id)
              }
            }
        }
    }
  }
}

/**
 * The implement also takes a "post update" hooks, which takes as arg the set of
 * actually updated (== property's value actually changed) nodes
 */
class HttpQueryDataSourceService(
    factRepository:     NodeFactRepository,
    interpolCompiler:   InterpolatedValueCompiler,
    onUpdatedHook:      (Set[NodeId], UpdateCause) => IOResult[Unit],
    globalPolicyMode:   () => IOResult[GlobalPolicyMode],
    escapeUrlVariables: Boolean
) extends QueryDataSourceService {

  val getHttp = new GetDataset(interpolCompiler, escapeUrlVariables)

  /*
   * The nodes a datasource applies to, decided by its own tenants: callbacks have system rights and
   * would update every node, and a user refresh would scope differently per user. Nodes are read with
   * system rights, then kept when the datasource reaches them.
   */
  extension (datasource: DataSource) private def reach: TenantReach = TenantReach.of(datasource.security)

  /*
   * We need a scheduler tailored for I/O, we are mostly doing http requests and
   * database things here
   */

  override def queryAll(datasource: DataSource, cause: UpdateCause): IOResult[Set[NodeUpdateResult]] = {
    query[Set[NodeUpdateResult]](
      "fetch data for all node",
      datasource,
      cause,
      (d: DataSourceType.HTTP) => queryAllByNode(datasource, d, globalPolicyMode, cause),
      (d: DataSourceType.HTTP) => queryAllByNode(datasource, d, globalPolicyMode, cause),
      s"All nodes data updated from data source '${datasource.name.value}' (${datasource.id.value})",
      s"Error when fetching data from data source '${datasource.name.value}' (${datasource.id.value}) for all nodes"
    )
  }

  override def queryOne(datasource: DataSource, nodeId: NodeId, cause: UpdateCause): IOResult[NodeUpdateResult] = {
    query[NodeUpdateResult](
      s"fetch data for node '${nodeId.value}'",
      datasource,
      cause,
      (d: DataSourceType.HTTP) => queryNodeByNode(datasource, d, globalPolicyMode, nodeId, cause),
      (d: DataSourceType.HTTP) => queryNodeByNode(datasource, d, globalPolicyMode, nodeId, cause),
      s"Data for node '${nodeId.value}' updated from data source '${datasource.name.value}' (${datasource.id.value})",
      s"Error when fetching data from data source '${datasource.name.value}' (${datasource.id.value}) for node '${nodeId.value}'"
    )
  }

  // done once for each run: on each request, it would be logged for each node
  private def warnIgnoredHeaders(datasource: DataSource): UIO[Unit] = {
    val ignored = datasource.sourceType match {
      case http: DataSourceType.HTTP => http.headers.keys.filter(QueryHttp.isManagedHeader).toList.sorted
    }
    ZIO
      .unless(ignored.isEmpty) {
        DataSourceLoggerPure.warn(
          s"Data source '${datasource.name.value}' (${datasource.id.value}): headers ${ignored.mkString("'", "', '", "'")} " +
          s"are managed by the HTTP client and are ignored"
        )
      }
      .unit
  }

  private def query[T](
      actionName: String,
      datasource: DataSource,
      cause:      UpdateCause,
      oneByOne:   DataSourceType.HTTP => IOResult[T],
      allInOne:   DataSourceType.HTTP => IOResult[T],
      successMsg: String,
      errorMsg:   String
  ): IOResult[T] = {
    // We need to special case by type of datasource
    (for {
      _   <- warnIgnoredHeaders(datasource)
      res <- (datasource.sourceType match {
               case t: DataSourceType.HTTP =>
                 (t.requestMode match {
                   case HttpRequestMode.OneRequestByNode         => oneByOne
                   case HttpRequestMode.OneRequestAllNodes(_, _) => allInOne
                 })(t)
             }).timed
      _   <- DataSourceLoggerPure.Timing.debug(
               s"[${res._1.toMillis} ms] '${actionName}' for data source '${datasource.name.value}' (${datasource.id.value})"
             )
    } yield res._2).foldZIO(
      err => DataSourceLoggerPure.error(Chained(errorMsg, err).fullMsg) *> err.fail,
      ok => DataSourceLoggerPure.trace(successMsg) *> ok.succeed
    )
  }

  private def buildOneNodeTask(
      datasourceId:     DataSourceId,
      datasource:       DataSourceType.HTTP,
      nodeInfo:         CoreNodeFact,
      policyServers:    Map[NodeId, CoreNodeFact],
      globalPolicyMode: GlobalPolicyMode,
      cause:            UpdateCause
  ): IOResult[NodeUpdateResult] = {
    (for {
      policyServer <- (policyServers.get(nodeInfo.rudderSettings.policyServerId) match {
                        case None    =>
                          Inconsistency(
                            s"PolicyServer with ID '${nodeInfo.rudderSettings.policyServerId.value}' was not found for node '${nodeInfo.fqdn}' ('${nodeInfo.id.value}'). Abort."
                          ).fail
                        case Some(p) => p.succeed
                      })
      // connection timeout: 5s ; getdata timeout: freq ?
      optProperty  <- getHttp.getNode(
                        datasourceId,
                        datasource,
                        nodeInfo,
                        policyServer,
                        globalPolicyMode,
                        datasource.requestTimeOut,
                        datasource.requestTimeOut
                      )
      nodeResult   <- QueryService.updateNode(nodeInfo, factRepository, optProperty, enforceSameOrigin = false)(using cause.cc)
    } yield {
      nodeResult
    }).chainError(
      s"Error when getting data from datasource '${datasourceId.value}' for node ${nodeInfo.fqdn} (${nodeInfo.id.value}):"
    )
  }

  def querySubsetByNode(
      datasourceId:     DataSourceId,
      datasource:       DataSourceType.HTTP,
      globalPolicyMode: () => IOResult[GlobalPolicyMode],
      info:             PartialNodeUpdate,
      cause:            UpdateCause,
      onUpdatedHook:    (Set[NodeId], UpdateCause) => IOResult[Unit]
  ): IOResult[Set[NodeUpdateResult]] = {

    def tasks(
        nodes:            Map[NodeId, CoreNodeFact],
        policyServers:    Map[NodeId, CoreNodeFact],
        globalPolicyMode: GlobalPolicyMode
    ): IOResult[List[Either[RudderError, NodeUpdateResult]]] = {

      /*
       * Here, we are executing all the task (one by node) in parallel. We want to limit the number of
       * parallel task, especially to limit the number of output request. It is not very fair to
       * do hundreds of simultaneous requests to the output server (and that make tests on macos
       * fail, see: http://www.rudder-project.org/redmine/issues/10341)
       */
      ZIO
        .foreachPar(nodes.values.toList) { nodeInfo =>
          buildOneNodeTask(datasourceId, datasource, nodeInfo, policyServers, globalPolicyMode, cause).either
        }
        .withParallelism(datasource.maxParallelRequest)
    }

    // give a timeout for the whole tasks sufficiently large, but that won't overlap too much on following runs
    val timeout = datasource.requestTimeOut

    // filter out nodes with "disabled" state
    val nodes = info.nodes.filter { case (_, v) => v.rudderSettings.state.isEnabled }

    for {
      mode              <- globalPolicyMode()
      _                 <- DataSourceLoggerPure.trace(s"Start querying data for ${nodes.size} nodes")
      (duration, tasks) <- tasks(nodes, info.policyServers, mode)
                             .timeout(timeout)
                             .notOptional(
                               s"Timeout error after ${zio.Duration.fromJava(timeout).render}"
                             )
                             .timed
      _                 <- DataSourceLoggerPure.trace(s"Done querying data for ${nodes.size} nodes in ${duration.render}")
      // execute hooks
      _                 <- onUpdatedHook(tasks.collect { case Right(NodeUpdateResult.Updated(id)) => id }.toSet, cause)
      gatherErrors      <- tasks.accumulatePure(identity).map(_.toSet).toIO
    } yield {
      gatherErrors
    }
  }

  def queryAllByNode(
      datasource:       DataSource,
      http:             DataSourceType.HTTP,
      globalPolicyMode: () => IOResult[GlobalPolicyMode],
      cause:            UpdateCause
  ): IOResult[Set[NodeUpdateResult]] = {

    for {
      all     <- factRepository.getAll()(using QueryContext.systemQC)
      // policy servers are required to build each node request, even when outside of the datasource tenants (root
      // is admin-only); they are only read
      nodes    = all.filter { case (_, n) => datasource.reach.reaches(n) }
      servers  = all.filter { case (_, n) => n.rudderSettings.isPolicyServer }
      updated <- querySubsetByNode(
                   datasource.id,
                   http,
                   globalPolicyMode,
                   PartialNodeUpdate(nodes.toMap, servers.toMap),
                   cause,
                   onUpdatedHook
                 )
    } yield {
      updated
    }
  }

  override def deleteAll(datasource: DataSourceId, cause: UpdateCause): IOResult[Set[NodeUpdateResult]] = {
    factRepository
      .getAll()(using QueryContext.systemQC)
      .flatMap(nodes => ZIO.foreach(nodes.values)(clear(datasource, _, cause)).map(_.toSet))
  }

  override def clearAll(datasource: DataSource, cause: UpdateCause): IOResult[Set[NodeUpdateResult]] = {
    factRepository
      .getAll()(using QueryContext.systemQC)
      .flatMap(nodes =>
        ZIO.foreach(nodes.values.filter(n => datasource.reach.reaches(n)))(clearIfSet(datasource.id, _, cause)).map(_.toSet)
      )
  }

  override def clearOne(datasource: DataSource, nodeId: NodeId, cause: UpdateCause): IOResult[NodeUpdateResult] = {
    factRepository.get(nodeId)(using QueryContext.systemQC).flatMap {
      case Some(node) if datasource.reach.reaches(node) => clearIfSet(datasource.id, node, cause)
      case _                                            => NodeUpdateResult.Unchanged(nodeId).succeed
    }
  }

  override def nodeTenantsChanged(
      datasource: DataSource,
      oldTag:     Option[SecurityTag],
      nodeId:     NodeId,
      cause:      UpdateCause
  ): IOResult[NodeUpdateResult] = {
    factRepository.get(nodeId)(using QueryContext.systemQC).flatMap {
      case Some(node) =>
        (datasource.reach.reaches(oldTag), datasource.reach.reaches(node)) match {
          case (true, false)                                                        => clearIfSet(datasource.id, node, cause)
          case (false, true) if datasource.enabled && datasource.runParam.onNewNode => queryOne(datasource, nodeId, cause)
          case _                                                                    => NodeUpdateResult.Unchanged(nodeId).succeed
        }
      case None       => NodeUpdateResult.Unchanged(nodeId).succeed
    }
  }

  // unlike deleteAll, a clear does not add an empty value to a node that has none
  private def clearIfSet(datasource: DataSourceId, node: CoreNodeFact, cause: UpdateCause): IOResult[NodeUpdateResult] = {
    if (node.properties.exists(_.name == datasource.value)) clear(datasource, node, cause)
    else NodeUpdateResult.Unchanged(node.id).succeed
  }

  // only a value set by datasources is cleared, a user property with the same name is left alone
  private def clear(datasource: DataSourceId, node: CoreNodeFact, cause: UpdateCause): IOResult[NodeUpdateResult] = {
    import com.normation.rudder.domain.properties.GenericProperty.*
    val clearProp = DataSource.nodeProperty(datasource.value, "".toConfigValue)
    QueryService.updateNode(node, factRepository, Some(clearProp), enforceSameOrigin = true)(using cause.cc)
  }

  def queryNodeByNode(
      datasource:       DataSource,
      http:             DataSourceType.HTTP,
      globalPolicyMode: () => IOResult[GlobalPolicyMode],
      nodeId:           NodeId,
      cause:            UpdateCause
  ): IOResult[NodeUpdateResult] = {

    def update(node: CoreNodeFact): IOResult[NodeUpdateResult] = {
      for {
        mode         <- globalPolicyMode()
        // the policy server is required, read with system rights (see queryAllByNode)
        policyServer <- factRepository.get(node.rudderSettings.policyServerId)(using QueryContext.systemQC)
        updated      <-
          buildOneNodeTask(datasource.id, http, node, policyServer.map(p => (p.id, p)).toMap, mode, cause)
            .timeout(http.requestTimeOut)
            .notOptional(
              s"Timeout error after ${http.requestTimeOut.asScala.toString()} for update of datasource '${datasource.id.value}'"
            )
        // post update hooks
        _            <- updated match {
                          case NodeUpdateResult.Updated(id) => onUpdatedHook(Set(id), cause)
                          case _                            => onUpdatedHook(Set(), cause)
                        }
      } yield {
        updated
      }
    }

    factRepository.get(nodeId)(using QueryContext.systemQC).flatMap {
      case Some(node) if datasource.reach.reaches(node) => update(node)
      // a node outside of the datasource tenants is not an error, the datasource just does not apply to it
      case Some(_)                                      =>
        DataSourceLoggerPure.debug(
          s"Node '${nodeId.value}' is outside of data source '${datasource.id.value}' tenants, skipping it"
        ) *> NodeUpdateResult.Unchanged(nodeId).succeed
      case None                                         => Inconsistency(s"The node with id '${nodeId.value}' was not found").fail
    }
  }

}
