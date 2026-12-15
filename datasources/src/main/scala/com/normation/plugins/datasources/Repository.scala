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
import com.normation.eventlog.ModificationId
import com.normation.inventory.domain.NodeId
import com.normation.plugins.PluginStatus
import com.normation.plugins.datasources.DataSourceSchedule.*
import com.normation.rudder.db.Doobie
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.tenants.*
import com.normation.utils.StringUuidGenerator
import com.normation.zio.*
import doobie.*
import doobie.implicits.*
import io.scalaland.chimney.syntax.*
import org.joda.time.DateTime
import zio.*
import zio.interop.catz.*
import zio.json.*
import zio.syntax.*

final case class PartialNodeUpdate(
    // the node to update
    nodes:         Map[NodeId, CoreNodeFact],
    // there policy servers
    policyServers: Map[NodeId, CoreNodeFact]
)

object DataSourceRepository {

  /*
   * Datasource ID must be a valid property key.
   * It should be normalized to [a-zA-Z09_-]
   */
  val validId = """([\p{Alnum}_-])+""".r
  def checkId(id: String): PureResult[Unit] = {
    if (validId.matches(id)) Right(())
    else Left(Inconsistency(s"Data source id must match ${validId.toString()} but was: '${id}''"))
  }
}

trait DataSourceRepository {

  /*
   * Retrieve IDs. This is useful to know what are the reserved
   * node properties names.
   * We only need the id because for now, the semantic is that
   * as soon as the datasource is defined, even if disabled,
   * the property can not be interactively managed.
   */
  def getAll: IOResult[Map[DataSourceId, DataSource]]

  def get(id: DataSourceId): IOResult[Option[DataSource]]

  def save(source: DataSource): IOResult[DataSource]

  def delete(id: DataSourceId): IOResult[DataSourceId]
}

/*
 * The datasources as they run: the stored ones, their schedulers and the values they set on nodes.
 * Everything here acts on the nodes a datasource reaches, whoever asked for it.
 */
trait LiveDataSourceRepository {

  def getAll: IOResult[Map[DataSourceId, DataSource]]

  def get(id: DataSourceId): IOResult[Option[DataSource]]

  def save(source: DataSource): IOResult[DataSource]

  // also clears the values the datasource set on nodes
  def delete(id: DataSourceId, cause: UpdateCause): IOResult[DataSourceId]

  // fetch data for all the nodes of an enabled datasource, and restart its schedule
  def refreshAllNodes(datasourceId: DataSourceId, cause: UpdateCause): IOResult[Unit]

  // fetch data for one node of an enabled datasource
  def refreshNode(nodeId: NodeId, datasourceId: DataSourceId, cause: UpdateCause): IOResult[Unit]
}

/*
 * Tenant-aware repository proxy for access to datasources with API, as per ADR 28945-tenant-filtering-repository-proxies
 */
class TenantDataSourceRepository(
    checkTenant: TenantCheckLogic,
    underlying:  LiveDataSourceRepository,
    fetch:       QueryDataSourceService
) {

  def getAll(using qc: QueryContext): IOResult[List[DataSource]] = {
    underlying.getAll.map(sources => checkTenant.filter(sources.values.toList.sortBy(_.id.value)))
  }

  def get(id: DataSourceId)(using qc: QueryContext): IOResult[Option[DataSource]] = {
    underlying.get(id).map(checkTenant.flatMap(_))
  }

  def save(source: DataSource)(using cc: ChangeContext): IOResult[DataSource] = {
    checkTenant.manageSave(source, underlying.get(source.id), Container.none)(ds => underlying.save(ds))
  }

  def delete(id: DataSourceId)(using cc: ChangeContext): IOResult[DataSourceId] = {
    checkTenant.manageDelete(underlying.get(id), IfAbsent.fail(s"Data source ${id.value} does not exist.")) { _ =>
      underlying.delete(id, UpdateCause(summon[ChangeContext]))
    }
  }

  def refreshAll()(using cc: ChangeContext): IOResult[Unit] = {
    forEachWritable(id => refreshAllNodes(id))
  }

  def refreshAllNodes(id: DataSourceId)(using cc: ChangeContext): IOResult[Unit] = {
    modify(id)(_ => underlying.refreshAllNodes(id, UpdateCause(summon[ChangeContext])).forkDaemon.unit)
  }

  def refreshNode(nodeId: NodeId)(using cc: ChangeContext): IOResult[Unit] = {
    forEachWritable(id => refreshNode(nodeId, id))
  }

  def refreshNode(nodeId: NodeId, id: DataSourceId)(using cc: ChangeContext): IOResult[Unit] = {
    modify(id)(_ => underlying.refreshNode(nodeId, id, UpdateCause(summon[ChangeContext])).forkDaemon.unit)
  }

  def clearAll(id: DataSourceId)(using cc: ChangeContext): IOResult[Set[NodeUpdateResult]] = {
    modify(id)(ds => fetch.clearAll(ds, UpdateCause(summon[ChangeContext])))
  }

  def clearOne(id: DataSourceId, nodeId: NodeId)(using cc: ChangeContext): IOResult[NodeUpdateResult] = {
    modify(id)(ds => fetch.clearOne(ds, nodeId, UpdateCause(summon[ChangeContext])))
  }

  private def modify[R](id: DataSourceId)(using cc: ChangeContext)(
      action: ChangeContext ?=> DataSource => IOResult[R]
  ): IOResult[R] = {
    checkTenant.manageModify(underlying.get(id), IfAbsent.fail(s"Data source ${id.value} does not exist."))(action)
  }

  // enabled datasources not visible in query context are skipped
  private def forEachWritable(action: DataSourceId => IOResult[Unit])(using cc: ChangeContext): IOResult[Unit] = {
    underlying.getAll.flatMap { sources =>
      ZIO.foreachDiscard(sources.values.filter(_.enabled).map(_.id)) { id =>
        action(id).catchAll(err =>
          DataSourceLoggerPure.debug(s"Data source '${id.value}' not refreshed for '${cc.actor.name}': ${err.fullMsg}")
        )
      }
    }
  }
}

/*
 * A trait that exposes the callbacks Rudder calls
 * when datasources need to be updated.
 */
trait DataSourceUpdateCallbacks {

  def onNewNode(node:                          NodeId):   IOResult[Unit]
  def onGenerationStarted(generationTimeStamp: DateTime): IOResult[Unit]

  // a node with new tenants may leave or enter the reach of datasources
  def onNodeTenantsChanged(node: NodeId, oldTag: Option[SecurityTag]): IOResult[Unit]

  /*
   * Initialise all datasource so that they are ready to schedule their
   * first data fetch or wait for other callbacks.
   *
   * Non periodic data source won't be updated with that call.
   * Periodic one will be updated in a random interval between
   * 1 minute and min(period / 2, 30 minute) to avoid to extenghish
   * all resources on them.
   */
  def startAll(): IOResult[Unit]

  /*
   * Define all datasource scheduler from data sources in backend
   */
  def initialize(): IOResult[Unit]
}

/*
 * Stored datasources which never run
 */
class NoRunDataSourceRepository(backend: DataSourceRepository) extends LiveDataSourceRepository {
  def getAll: IOResult[Map[DataSourceId, DataSource]] = backend.getAll
  def get(id:                       DataSourceId): IOResult[Option[DataSource]] = backend.get(id)
  def save(source:                  DataSource): IOResult[DataSource] = backend.save(source)
  def delete(id:                    DataSourceId, cause:  UpdateCause): IOResult[DataSourceId] = backend.delete(id)
  def refreshAllNodes(datasourceId: DataSourceId, cause:  UpdateCause): IOResult[Unit] = ZIO.unit
  def refreshNode(nodeId:           NodeId, datasourceId: DataSourceId, cause: UpdateCause): IOResult[Unit] = ZIO.unit
}

class MemoryDataSourceRepository extends DataSourceRepository {
  def print(s: String) = ZIO.consoleWith(_.printLine(s))

  private val sourcesRef = zio.Ref.make(Map[DataSourceId, DataSource]()).runNow

  def getAll: IOResult[Map[DataSourceId, DataSource]] = sourcesRef.get

  def get(id: DataSourceId): IOResult[Option[DataSource]] = sourcesRef.get.map(_.get(id))

  def save(source: DataSource): IOResult[DataSource] =
    sourcesRef.update(sources => sources + ((source.id, source))) *> source.succeed

  def delete(id: DataSourceId): IOResult[DataSourceId] =
    sourcesRef.update(sources => sources - (id)) *> id.succeed
}

/**
 * This is the higher level repository facade that is managine the "live"
 * instance of datasources, with the scheduling initialisation and update
 * on different repository action.
 *
 * It doesn't deal at all with the serialisation / deserialisation of data source
 * in data base.
 */
class DataSourceRepoImpl(
    backend:      DataSourceRepository,
    fetch:        QueryDataSourceService,
    uuidGen:      StringUuidGenerator,
    pluginStatus: PluginStatus
) extends LiveDataSourceRepository with DataSourceUpdateCallbacks {

  val dataSourcesLock = Semaphore.make(1).runNow

  /*
   * Be careful, ALL modification to datasource must be synchronized
   */
  private[datasources] object datasources extends AnyRef {
    private val semaphore                = Semaphore.make(1).runNow
    private[datasources] val internalRef = Ref.make(Map[DataSourceId, DataSourceScheduler]()).runNow

    // utility methods on datasources
    // stop a datasource - must be called when the datasource still in "datasources"
    private[datasources] def stop(id: DataSourceId): IOResult[Unit] = {
      DataSourceLoggerPure.debug(s"Stopping data source with id '${id.value}'") *>
      internalRef.get.flatMap(_.get(id) match {
        case None      => DataSourceLoggerPure.trace(s"Data source with id ${id.value} was not found running")
        case Some(dss) => dss.cancel()
      })
    }

    def save(dss: DataSourceScheduler): IOResult[Unit]                                   = semaphore.withPermit {
      stop(dss.datasource.id) *>
      internalRef.update(_ + (dss.datasource.id -> dss))
    }
    def delete(id: DataSourceId) = semaphore.withPermit {
      stop(id) *>
      internalRef.update(_ - id)
    }
    // get all - return an immutable map
    def all():                          IOResult[Map[DataSourceId, DataSourceScheduler]] = semaphore.withPermit(internalRef.get)
  }

  // Initialize data sources scheduler, with all sources present in backend
  def initialize(): IOResult[Unit] = {
    getAll
      .flatMap(sources => {
        ZIO
          .foreach(sources.toList) {
            case (_, source) =>
              updateDataSourceScheduler(source, Some(source.runParam.schedule.duration))
          }
          .unit
      })
      .chainError("Error when initializing datasources")
  }

  // get datasource scheduler which match the condition
  private def foreachDatasourceScheduler(
      condition: DataSource => Boolean
  )(action: DataSourceScheduler => IOResult[Unit]): IOResult[Unit] = {
    datasources
      .all()
      .flatMap(m => {
        ZIO.foreach(m.toList) {
          case (_, dss) =>
            if (condition(dss.datasource)) {
              action(dss)
            } else {
              DataSourceLoggerPure.debug(
                s"Skipping data source '${dss.datasource.name}' (${dss.datasource.id.value}): disabled or trigger not configured"
              )
            }
        }
      })
      .unit
  }

  private def updateDataSourceScheduler(source: DataSource, delay: Option[Duration]): IOResult[Unit] = {
    // create live instance
    val dss = new DataSourceScheduler(
      source,
      pluginStatus,
      () => ModificationId(uuidGen.newUuid),
      (cause: UpdateCause) => fetch.queryAll(source, cause).unit
    )
    datasources.save(dss) *> (
      // start new
      delay match {
        case None    =>
          dss.restartScheduleTask()
        case Some(d) =>
          dss.startWithDelay(d)
      }
    )
  }

  ///
  ///         DB READ ONLY
  /// read only method are just forwarder to backend
  ///
  override def getAll: IOResult[Map[DataSourceId, DataSource]] = {
    DataSourceLoggerPure.ifDebugEnabled {
      (for {
        all <- datasources.all()
        _   <- DataSourceLoggerPure.debug(s"Live data sources: ${all.map {
                   case (_, dss) =>
                     s"'${dss.datasource.name.value}' (${dss.datasource.id.value}): ${if (dss.datasource.enabled) "enabled"
                       else "disabled"}"
                 }.mkString("; ")}")
      } yield ()).catchAll(ex => DataSourceLoggerPure.error(s"Error when trying to log trace datasource: ${ex.fullMsg}"))
    } *> backend.getAll
  }

  override def get(id: DataSourceId): IOResult[Option[DataSource]] = backend.get(id)

  ///
  ///         DB WRITE ONLY
  /// write methods need to manage the "live" scheduler
  /// write methods need to be synchronised to keep consistency between
  /// the backend and the live data (the self-consistency of live data
  /// is ensured in the datasources object).
  /// All the lock are on datasources object.

  /*
   * on update, we need to stop the corresponding optionally existing
   * scheduler, and update with the new one.
   */
  override def save(source: DataSource): IOResult[DataSource] = dataSourcesLock.withPermit {
    // only create/update the "live" instance if the backend succeed
    for {
      _ <- backend
             .save(source)
             .chainError(s"Error when saving data source '${source.name.value}' (${source.id.value})")
             .tapError(err => DataSourceLoggerPure.error(err.fullMsg))
      _ <- updateDataSourceScheduler(source, delay = None)
      _ <- DataSourceLoggerPure.debug(s"Data source '${source.name.value}' (${source.id.value}) updated")
    } yield {
      source
    }
  }

  /*
   * delete need to clean existing live resource
   */
  override def delete(id: DataSourceId, cause: UpdateCause): IOResult[DataSourceId] = dataSourcesLock.withPermit {
    // start by cleaning
    datasources.delete(id) *>
    backend.delete(id) *>
    fetch.deleteAll(id, cause) *>
    DataSourceLoggerPure
      .info(
        s"Datasource with id '${id.value}' was correctly deleted and relative node properties deleted. Cause: ${cause}"
      )
      .map(_ => id)
  }

  ///
  ///        CALLBACKS
  ///

  // no need to synchronize callback, they only
  // need a reference to the immutable datasources map.

  override def onNewNode(nodeId: NodeId): IOResult[Unit] = {
    DataSourceLoggerPure.info(s"Fetching data from data source for new node '${nodeId}'") *>
    foreachDatasourceScheduler(ds => ds.enabled && ds.runParam.onNewNode) { dss =>
      val msg =
        s"Fetching data for data source ${dss.datasource.name.value} (${dss.datasource.id.value}) for new node '${nodeId.value}'"
      DataSourceLoggerPure.debug(msg) *>
      // no scheduler reset for new node
      fetch
        .queryOne(
          dss.datasource,
          nodeId,
          UpdateCause(ChangeContext.newForRudder(Some(msg), Some(ModificationId(uuidGen.newUuid))))
        )
        .unit // error is logged in query
    }
  }

  // disabled datasources too: their values must not stay on a node they do not reach anymore
  override def onNodeTenantsChanged(nodeId: NodeId, oldTag: Option[SecurityTag]): IOResult[Unit] = {
    foreachDatasourceScheduler(_ => true) { dss =>
      val msg =
        s"Updating data source ${dss.datasource.name.value} (${dss.datasource.id.value}) for node '${nodeId.value}' whose tenants changed"
      DataSourceLoggerPure.debug(msg) *>
      fetch
        .nodeTenantsChanged(
          dss.datasource,
          oldTag,
          nodeId,
          UpdateCause(ChangeContext.newForRudder(Some(msg), Some(ModificationId(uuidGen.newUuid))))
        )
        .unit
        .catchAll(err => DataSourceLoggerPure.error(err.fullMsg))
    }
  }

  override def onGenerationStarted(generationTimeStamp: DateTime): IOResult[Unit] = {
    DataSourceLoggerPure.info(s"Fetching data from data source for all node for generation ${generationTimeStamp.toString()}")
    foreachDatasourceScheduler(ds => ds.enabled && ds.runParam.onGeneration) { dss =>
      // for that one, do a scheduler restart
      val msg =
        s"Getting data for source ${dss.datasource.name.value} for policy generation started at ${generationTimeStamp.toString()}"
      DataSourceLoggerPure.debug(msg) *>
      dss.doActionAndSchedule(
        fetch
          .queryAll(
            dss.datasource,
            UpdateCause(
              ChangeContext.newForRudder(Some(msg), Some(ModificationId(uuidGen.newUuid))),
              triggeredByGeneration = true
            )
          )
          .unit
      )
    }
  }

  override def refreshAllNodes(datasourceId: DataSourceId, cause: UpdateCause): IOResult[Unit] = {
    DataSourceLoggerPure.info(
      s"Fetching data from data source '${datasourceId.value}' for all node because ${cause.actor.name} asked for it"
    ) *>
    foreachDatasourceScheduler(ds => ds.enabled && ds.id == datasourceId) { dss =>
      // for that one, do a scheduler restart
      val msg = s"Refreshing data from data source ${dss.datasource.name.value} on user ${cause.actor.name} request"
      DataSourceLoggerPure.debug(msg) *>
      dss.doActionAndSchedule(fetch.queryAll(dss.datasource, cause.withMsg(msg)).unit)
    }
  }

  override def refreshNode(nodeId: NodeId, datasourceId: DataSourceId, cause: UpdateCause): IOResult[Unit] = {
    DataSourceLoggerPure.info(
      s"Fetching data from data source for node '${nodeId.value}' because '${cause.actor.name}' asked for it"
    ) *>
    foreachDatasourceScheduler(ds => ds.enabled && ds.id == datasourceId) { dss =>
      // for that one, no scheduler restart
      val msg =
        s"Fetching data for data source ${dss.datasource.name.value} (${dss.datasource.id.value}) for node '${nodeId.value}' on user '${cause.actor.name}' request"
      DataSourceLoggerPure.debug(msg) *>
      fetch.queryOne(dss.datasource, nodeId, cause.withMsg(msg)).unit
    }
  }

  override def startAll(): IOResult[Unit] = {
    // sort by period (the least frequent the last),
    // then start them every minutes
    val toStart = datasources
      .all()
      .map(_.values.flatMap { dss =>
        dss.datasource.runParam.schedule match {
          case Scheduled(d) => Some((d, dss))
          case _            => None
        }
      }.toList.sortBy(_._1.toMillis).zipWithIndex)

    toStart.map(l => {
      ZIO.foreach(l) {
        case ((period, dss), i) =>
          dss.startWithDelay((i + 1).minutes)
      }
    })
  }

}

class DataSourceJdbcRepository(
    doobie: Doobie
) extends DataSourceRepository {

  import doobie.*

  override def getAll: IOResult[Map[DataSourceId, DataSource]] = {
    transactIOResult("Error when getting datasource")(xa => {
      DataSourceJdbcRepository.getAllSQL
        .to[Vector]
        .map(_.map(ds => (ds.id, ds)).toMap)
        .transact(xa)
    })
  }

  override def get(sourceId: DataSourceId): IOResult[Option[DataSource]] = {
    transactIOResult(s"Error when getting datasource '${sourceId.value}'")(xa =>
      DataSourceJdbcRepository.getSQL(sourceId).option.transact(xa)
    )
  }

  override def save(source: DataSource): IOResult[DataSource] = {
    val fullDataSource = source.transformInto[FullDataSource]
    def insert         = DataSourceJdbcRepository.insertDataSourceSQL(source.id, fullDataSource)
    def update         = DataSourceJdbcRepository.updateDataSourceSQL(source.id, fullDataSource)
    import cats.implicits.*
    val sql            = for {
      rowsAffected <- update.run
      result       <- rowsAffected match {
                        case 0 =>
                          DataSourceLoggerPure.logEffect.debug(s"source ${source.id} is not present in database, creating it")
                          insert.run
                        case 1 => 1.pure[ConnectionIO]
                        case n => throw new RuntimeException(s"Expected 0 or 1 change, not ${n} for ${source.id}")
                      }
    } yield {
      result
    }

    DataSourceRepository.checkId(source.id.value).toIO *>
    (DataSource.reservedIds.get(source.id) match {
      case None =>
        transactIOResult(s"Error when saving datasource '${source.id.value}'")(xa => sql.map(_ => source).transact(xa))

      case Some(msg) =>
        Inconsistency(s"You can't use the reserved data sources id '${source.id.value}': ${msg}").fail
    })
  }

  override def delete(sourceId: DataSourceId): IOResult[DataSourceId] = {
    transactIOResult(s"Error when deleting datasource '${sourceId.value}'")(xa =>
      DataSourceJdbcRepository.deleteSQL(sourceId).run.map(_ => sourceId).transact(xa)
    )
  }

}

object DataSourceJdbcRepository {
  import com.normation.plugins.datasources.DataSourceJsonCodec.*

  // Datasource properties is stored as a string in the database column
  implicit val dataSourceGet: Get[DataSourceProperties] = Get[String].temap(_.fromJson[DataSourceProperties])
  // The 'id' is also written in the fields of the datasource properties (we keep writing it for compatibility but we may use the same format as for the read)
  implicit val dataSourcePut: Put[FullDataSource]       = Put[String].contramap(_.toJson)

  implicit private val dataSourceRead: Read[DataSource] = {
    Read[(DataSourceId, DataSourceProperties)].map { case (id, ds) => ds.toDataSource(id) }
  }

  def getIdsSQL = {
    sql"""select id from datasources""".query[DataSourceId]
  }

  def getAllSQL = {
    sql"""select id, properties from datasources""".query[DataSource]
  }

  def getSQL(id: DataSourceId) = {
    sql"""select id, properties from datasources where id = ${id}""".query[DataSource]
  }

  def insertDataSourceSQL(id: DataSourceId, fullDataSource: FullDataSource) = {
    sql"""insert into datasources (id, properties) values (${id}, ${fullDataSource})""".update
  }

  def updateDataSourceSQL(id: DataSourceId, fullDataSource: FullDataSource) = {
    sql"""update datasources set properties = ${fullDataSource} where id = ${id}""".update
  }

  def deleteSQL(id: DataSourceId) = {
    sql"""delete from datasources where id = ${id}""".update
  }
}
