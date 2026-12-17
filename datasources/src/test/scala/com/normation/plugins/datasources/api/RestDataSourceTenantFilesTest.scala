/*
 *************************************************************************************
 * Copyright 2026 Normation SAS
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

package com.normation.plugins.datasources.api

import better.files.File
import com.normation.errors.IOResult
import com.normation.errors.effectUioUnit
import com.normation.inventory.domain.NodeId
import com.normation.plugins.AlwaysEnabledPluginStatus
import com.normation.plugins.datasources.*
import com.normation.rudder.MockNodes
import com.normation.rudder.MockTenants
import com.normation.rudder.domain.policies.GlobalPolicyMode
import com.normation.rudder.domain.policies.PolicyMode
import com.normation.rudder.domain.policies.PolicyModeOverrides
import com.normation.rudder.rest.RestTestSetUp
import com.normation.rudder.rest.TraitTestApiFromYamlFiles
import com.normation.rudder.services.nodes.PropertyEngineServiceImpl
import com.normation.rudder.services.policies.InterpolatedValueCompilerImpl
import com.normation.rudder.tenants.ChangeContext
import com.normation.rudder.tenants.SecurityTag
import com.normation.rudder.tenants.TenantId
import java.nio.file.Files
import org.junit.runner.RunWith
import zio.*
import zio.test.*
import zio.test.junit.ZTestJUnitRunner

/*
 * The datasource API for each test user of `TestUserService` (admin, zoneA, zoneAB, zoneB read-only, zoneC, noTenant),
 * with tenants enabled. Tenants zoneA and zoneB exist, zoneC does not.
 */
@RunWith(classOf[ZTestJUnitRunner])
class RestDataSourceTenantFilesTest extends ZIOSpecDefault {

  val restTestSetUp = RestTestSetUp.newEnv

  val datasourceRepo = new NoRunDataSourceRepository(new MemoryDataSourceRepository())

  val mockTenants    = new MockTenants()
  val mockNodes      = new MockNodes(mockTenants)
  val dataSourceApi9 = new DataSourceApiImpl(
    new TenantDataSourceRepository(
      mockTenants.checkTenant,
      datasourceRepo,
      new HttpQueryDataSourceService(
        mockNodes.nodeFactRepo,
        new InterpolatedValueCompilerImpl(new PropertyEngineServiceImpl(List.empty)),
        (_, _) => ZIO.unit,
        () => ZIO.succeed(GlobalPolicyMode(PolicyMode.Enforce, PolicyModeOverrides.Always)),
        escapeUrlVariables = true
      )
    ),
    mockNodes.nodeFactRepo,
    restTestSetUp.uuidGen
  )(using AlwaysEnabledPluginStatus)

  val (rudderApi, liftRules) =
    TraitTestApiFromYamlFiles.buildLiftRules(dataSourceApi9 :: Nil, restTestSetUp.apiVersions, restTestSetUp.userService)

  val tmpDir: File = File(Files.createTempDirectory("rudder-test-"))

  val zoneA: Option[SecurityTag] = Some(SecurityTag.ByTenants(Chunk(TenantId("zoneA"))))

  def seed(id: String, security: Option[SecurityTag]): DataSource = DataSource(
    DataSourceId(id),
    DataSourceName(""),
    DataSourceType.HTTP(
      "",
      Map(),
      HttpMethod.GET,
      Map(),
      false,
      "",
      DataSourceType.HTTP.defaultMaxParallelRequest,
      HttpRequestMode.OneRequestByNode,
      DataSource.defaultDuration,
      MissingNodeBehavior.Delete
    ),
    DataSourceRunParameters(DataSourceSchedule.NoSchedule(DataSource.defaultDuration), false, false),
    "",
    false,
    DataSource.defaultDuration,
    security
  )

  override def spec: Spec[TestEnvironment & Scope, Any] = {
    suite("Tenant-aware datasource REST API tests (multi-user)") {
      for {
        _ <- mockTenants.tenantRepo.setTenantEnabled(true)
        _ <- ZIO.foreachDiscard(
               List(
                 seed("ds-admin", None),
                 seed("ds-open-ro", Some(SecurityTag.OpenRo)),
                 seed("ds-open-rw", Some(SecurityTag.OpenRw)),
                 seed("ds-zone-a", zoneA),
                 seed("ds-zone-b", Some(SecurityTag.ByTenants(Chunk(TenantId("zoneB")))))
               )
             )(datasourceRepo.save)
        _ <- mockNodes.nodeFactRepo.setSecurityTag(NodeId("node1"), zoneA)(using
               ChangeContext.newForRudder(Some("seed tenant node"))
             )
        s <- TraitTestApiFromYamlFiles.doTest(
               "datasources_api_tenant",
               tmpDir / "templates",
               liftRules,
               restTestSetUp.userService,
               Nil,
               Map.empty
             )
        _ <- effectUioUnit(
               if (java.lang.System.getProperty("tests.clean.tmp") != "false") IOResult.attempt(restTestSetUp.cleanup())
               else ZIO.unit
             )
      } yield s
    } @@ TestAspect.sequential
  }
}
