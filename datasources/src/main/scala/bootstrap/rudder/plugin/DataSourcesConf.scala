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

package bootstrap.rudder.plugin

import bootstrap.liftweb.RudderConfig
import bootstrap.liftweb.RudderProperties
import com.normation.errors.*
import com.normation.inventory.domain.NodeId
import com.normation.plugins.PluginStatus
import com.normation.plugins.RudderPluginModule
import com.normation.plugins.datasources.*
import com.normation.plugins.datasources.api.DataSourceApiImpl
import com.normation.rudder.batch.AsyncDeploymentActor
import com.normation.rudder.batch.AutomaticStartDeployment
import com.normation.rudder.domain.eventlog.RudderEventActor
import com.normation.rudder.facts.nodes.CoreNodeFactChangeEventCallback
import com.normation.rudder.facts.nodes.NodeFactChangeEvent
import com.normation.rudder.services.policies.PromiseGenerationHooks
import com.normation.zio.*
import com.typesafe.config.ConfigException
import org.joda.time.DateTime
import zio.*

/*
 * An update hook which triggers a configuration generation if needed
 */
class OnUpdatedNodeRegenerate(regenerate: AsyncDeploymentActor) {
  def hook(updatedNodeIds: Set[NodeId], cause: UpdateCause): IOResult[Unit] = {
    // we don't trigger a new update if the update cause was during a generation
    IOResult.attempt(if (!cause.triggeredByGeneration && updatedNodeIds.nonEmpty) {
      regenerate ! AutomaticStartDeployment(cause.modId, RudderEventActor)
    })
  }
}

/*
 * Actual configuration of the data sources logic
 */
object DatasourcesConf extends RudderPluginModule {

  import bootstrap.liftweb.RudderConfig as Cfg

  // Hardening of URL interpolation: since https://issues.rudder.io/issues/30192 we want to escape URLs by default
  val ESCAPE_URL_VARIABLES_PROP          = "rudder.plugin.datasources.escapeUrlVariables"
  val ESCAPE_URL_VARIABLES_DEFAULT_VALUE = true

  lazy val escapeUrlVariables: Boolean = {
    try {
      RudderProperties.config.getBoolean(ESCAPE_URL_VARIABLES_PROP)
    } catch {
      case _:  ConfigException.Missing =>
        DataSourceLoggerPure.logEffect.info(
          s"Property '${ESCAPE_URL_VARIABLES_PROP}' is not defined, using default value '${ESCAPE_URL_VARIABLES_DEFAULT_VALUE}'"
        )
        ESCAPE_URL_VARIABLES_DEFAULT_VALUE
      case ex: ConfigException         =>
        DataSourceLoggerPure.logEffect.error(
          s"Error when reading property '${ESCAPE_URL_VARIABLES_PROP}', using default value '${ESCAPE_URL_VARIABLES_DEFAULT_VALUE}': ${ex.getMessage}"
        )
        ESCAPE_URL_VARIABLES_DEFAULT_VALUE
    }
  }

  // by build convention, we have only one of that on the classpath
  lazy val pluginStatusService = new CheckRudderPluginEnableImpl(RudderConfig.nodeFactRepository, RudderConfig.instanceIdService)

  lazy val regenerationHook = new OnUpdatedNodeRegenerate(RudderConfig.asyncDeploymentAgent)

  lazy val queryService = new HttpQueryDataSourceService(
    Cfg.nodeFactRepository,
    Cfg.interpolationCompiler,
    regenerationHook.hook,
    () => Cfg.configService.rudder_global_policy_mode(),
    escapeUrlVariables
  )

  lazy val dataSourceRepository = new DataSourceRepoImpl(
    new DataSourceJdbcRepository(Cfg.doobie),
    queryService,
    Cfg.stringUuidGenerator,
    pluginStatusService
  )

  // add data source pre-deployment update hook
  Cfg.policyGenerationHookService
    .appendPreGenCodeHook(new PromiseGenerationHooks() {
      override def beforeDeploymentSync(generationTime: DateTime): IOResult[Unit] = {
        // that doesn't actually wait for the return. Not sure how to do it.
        dataSourceRepository.onGenerationStarted(generationTime)
      }
    })
    .runNow

  Cfg.nodeFactRepository
    .registerChangeCallbackAction(
      CoreNodeFactChangeEventCallback(
        "update-datasource-new-node",
        ev => {
          ev.event match {
            case NodeFactChangeEvent.Accepted(node, _) => dataSourceRepository.onNewNode(node.id)
            case _                                     => ZIO.unit
          }
        }
      )
    )
    .runNow

  Cfg.nodeFactRepository
    .registerChangeCallbackAction(
      CoreNodeFactChangeEventCallback(
        "update-datasource-node-tenants",
        ev => {
          ev.event match {
            case NodeFactChangeEvent.Updated(old, next, _) if old.rudderSettings.security != next.rudderSettings.security =>
              dataSourceRepository.onNodeTenantsChanged(next.id, old.rudderSettings.security)
            case _                                                                                                        => ZIO.unit
          }
        }
      )
    )
    .runNow

  given apiStatus: PluginStatus = pluginDef.status

  val dataSourceApi9 = new DataSourceApiImpl(
    new TenantDataSourceRepository(Cfg.tenantCheckLogic, dataSourceRepository, queryService),
    Cfg.nodeFactRepository,
    Cfg.stringUuidGenerator
  )

  override lazy val pluginDef: DataSourcesPluginDef = new DataSourcesPluginDef(DatasourcesConf.pluginStatusService)

}
