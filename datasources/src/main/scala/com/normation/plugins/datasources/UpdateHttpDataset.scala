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

import cats.syntax.all.*
import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.JsonPath
import com.normation.errors.*
import com.normation.rudder.domain.policies.GlobalPolicyMode
import com.normation.rudder.domain.properties.GenericProperty
import com.normation.rudder.domain.properties.GenericProperty.*
import com.normation.rudder.domain.properties.NodeProperty
import com.normation.rudder.facts.nodes.CoreNodeFact
import com.normation.rudder.rest.RestClientUtils
import com.normation.rudder.services.policies.InterpolatedValueCompiler
import com.normation.rudder.services.policies.ParamInterpolationContext
import com.normation.zio.*
import com.softwaremill.quicklens.*
import com.typesafe.config.ConfigValue
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import net.minidev.json.JSONArray
import net.minidev.json.JSONStyle
import net.minidev.json.JSONValue
import org.springframework.web.util.UriComponentsBuilder
import scala.util.chaining.*
import zio.*
import zio.json.*
import zio.syntax.*

/*
 * This file contain the logic to update dataset from an
 * HTTP Datasource.
 * More specifically, it allows to:
 * - query a node endpoint using node specific properties,
 * - select a sub-json,
 * - save it in the node properties.
 */

/*
 * The whole service:
 * - from a datasource and node context,
 * - get the node datasource URL,
 * - query it,
 * - parse the json result,
 * - return a rudder property with the content.
 */
class GetDataset(valueCompiler: InterpolatedValueCompiler, escapeUrlVariables: Boolean) {

  val compiler = new InterpolateNode(valueCompiler)

  /*
   * Interpolate the URL template, and default its scheme to https.
   * The result is a validated URI
   */
  private[datasources] def expandUrl(expand: String => IOResult[String], template: String): IOResult[URI] = {
    // we apply normalization of https before having a URI since it is not directly inferred in URI
    def toURI(url: String): IOResult[URI] = {
      val normalized = InterpolatedUrl.normalize(url)
      val escaped    = {
        if (escapeUrlVariables) InterpolatedUrl.escapeIllegalChars(normalized)
        else InterpolatedUrl.validateURI(normalized)
      }
      escaped.toIO
    }

    expand(template)
      .flatMap(toURI)
      .tap(InterpolatedUrl.checkSameOrigin(template)(_).toIO)
      .chainError(s"Error when trying to parse URL: ${template}")
  }

  /**
   * Get the node property for the configured datasource.
   * Return an Option[NodeProperty], where None mean "don't change
   * existing state", and Some(nodeProperty) means "change existing
   * state for node property name to node property value".
   */
  def getNode(
      datasourceName:    DataSourceId,
      datasource:        DataSourceType.HTTP,
      node:              CoreNodeFact,
      policyServer:      CoreNodeFact,
      globalPolicyMode:  GlobalPolicyMode,
      connectionTimeout: Duration,
      readTimeOut:       Duration
  ): IOResult[Option[NodeProperty]] = {
    // utility to expand both key and values of a map
    def expandMap(expand: String => IOResult[String], map: Map[String, String]): IOResult[Map[String, String]] = {
      (ZIO
        .foreach(map.toList) {
          case (key, value) =>
            (for {
              newKey   <- expand(key)
              newValue <- expand(value)
            } yield {
              (newKey, newValue)
            })
        })
        .map(_.toMap)
    }

    // actual logic

    val expand = compiler.compileInput(node, policyServer, globalPolicyMode)

    for {
      url        <- expandUrl(expand, datasource.url)
      path       <- expand(datasource.path).chainError(s"Error when trying to compile JSON path ${datasource.path}")
      headers    <- expandMap(expand, datasource.headers)
      httpParams <- expandMap(expand, datasource.params)
      time_0     <- currentTimeMillis
      body       <- QueryHttp
                      .QUERY(datasource.httpMethod, url, headers, httpParams, datasource.sslCheck, connectionTimeout, readTimeOut)
                      .chainError(s"Error when fetching data from ${url}")
      time_1     <- currentTimeMillis
      _          <- DataSourceLoggerPure.Timing.trace(
                      s"[${time_1 - time_0} ms] node '${node.id.value}': GET ${headers.map { case (k, v) => s"$k=$v" }
                          .mkString("[", "|", "]")} ${url} // ${path}"
                    )
      optJson    <- body match {
                      case Some(body) =>
                        JsonSelect
                          .fromPath(path, body)
                          .map(x => Some(x))
                          .chainError(s"Error when extracting sub-json at path ${path} from ${body}")
                      // this mean we got a 404 => choose behavior based on onMissing value
                      case None       =>
                        datasource.missingNodeBehavior match {
                          case MissingNodeBehavior.Delete              => Some("".toConfigValue).succeed
                          case MissingNodeBehavior.DefaultValue(value) => Some(value).succeed
                          case MissingNodeBehavior.NoChange            => None.succeed
                        }
                    }
    } yield {
      // optJson is an Option[value] (None meaning: don't change the existing value, that case is processed elsewhere).
      optJson.map(DataSource.nodeProperty(datasourceName.value, _))
    }
  }

}

object InterpolatedUrl {

  // Parse and validate URI with escaping:
  // this implies to percent-encode what is illegal in each URL component, '%' included.
  // Spring web utils allow us to encode with RFC3986 and escape non-ASCII characters, before creating URI
  def escapeIllegalChars(url: String): PureResult[URI] = {
    Either
      .catchOnly[IllegalArgumentException](
        // just UriComponentsBuilder.fromUriString(url).build().toUri will leave non-ASCII
        // we escaped them before, see https://issues.rudder.io/issues/30192
        URI.create(UriComponentsBuilder.fromUriString(url).encode().toUriString)
      )
      .leftMap(e => Inconsistency(s"'${url}' is not a valid URL: ${e.getMessage}"))

  }

  // Validate a URI without escaping: consider the URL as already encoded. Invalid URI chars like spaces will make it fail.
  // We don't want to use spring web since we do not need to escape even non-ASCII characters
  def validateURI(url: String): PureResult[URI] = {
    PureResult
      .attempt(s"'${url}' is not a valid URL")(
        URI.create(url)
      )
      .leftMap(e => Inconsistency(e.fullMsg))
  }

  def normalize(url: String): String = {
    // need trimming because URI.create(" https://") throws an Exception
    val trimmed = url.trim
    if (trimmed.contains("://")) trimmed
    else s"https://${trimmed}"
  }

  /**
   * Attempt checking valid URI, against an initial one to compare base.
   * If reference is not a valid URI, it may be interpolated which is something we don't support checking against.
   */
  def checkSameOrigin(ref: String)(url: URI): PureResult[Unit] = {
    // URI.getHost is null for hosts that are not valid DNS names (e.g. with '_'), fall back to the whole authority
    def origin(u: URI) = (
      Option(u.getScheme).map(_.toLowerCase),
      Option(u.getHost).orElse(Option(u.getRawAuthority)).map(_.toLowerCase),
      u.getPort
    )

    validateURI(normalize(ref)) match {
      case Left(e)  =>
        DataSourceLoggerPure.logEffect.info(
          s"The supplied URL '${url}' is not valid or is using variables, which are not safe to use within URL domains." +
          s"Skipping check against the base origin '${ref}'.\n" +
          s"Details: ${e.msg}"
        )
        Right(())
      case Right(r) =>
        Either.cond(
          origin(url) == origin(r),
          (),
          Inconsistency(
            s"URL '${url}': ${origin(url)} does not have the same scheme, host and port as its base URL '${r}': ${origin(r)}"
          )
        )
    }
  }
}

/*
 * Timeout are given in Milleseconds
 */
object QueryHttp {

  /*
   * Headers that the HTTP client sets itself: it refuses to build a request when they are given, so we ignore them.
   * See https://issues.rudder.io/issues/30486
   */
  private val managedHeaders = Set("connection", "content-length", "expect", "host", "upgrade")
  def isManagedHeader(name: String): Boolean = managedHeaders.contains(name.toLowerCase)

  // the URL is already encoded: without `build(true)`, its '%' would be encoded again
  private def withQueryParams(url: URI, params: Map[String, String]): URI = {
    if (params.isEmpty) url
    else {
      UriComponentsBuilder
        .fromUri(url)
        .query(RestClientUtils.formUrlEncodedBody(params.toList))
        .build(true)
        .toUri
    }
  }

  /*
   * Simple synchronous http get/post, return the response
   * body as a string.
   */
  def QUERY(
      method:            HttpMethod,
      url:               URI,
      headers:           Map[String, String],
      params:            Map[String, String],
      checkSsl:          Boolean,
      connectionTimeout: Duration,
      readTimeOut:       Duration
  ): IOResult[Option[String]] = {
    // certificate verification is ignored when `checkSsl` is false, thanks to `RestClientUtils#dangerousIgnoreCertValidation`
    val client = {
      val builder = HttpClient.newBuilder().connectTimeout(connectionTimeout.asJava)
      if (checkSsl) builder.build()
      else builder.sslContext(RestClientUtils.dangerousIgnoreCertValidation).build()
    }

    val request = IOResult.attempt {
      val userHeaders    = headers.toList.filterNot { case (name, _) => isManagedHeader(name) }
      val hasContentType = userHeaders.exists { case (name, _) => name.equalsIgnoreCase("Content-Type") }

      HttpRequest.newBuilder
        .timeout(readTimeOut.asJava)
        .tap(b => userHeaders.foreach { case (name, value) => b.header(name, value) })
        .tap(b => {
          method match {
            case HttpMethod.GET  =>
              b.uri(withQueryParams(url, params))
            case HttpMethod.POST =>
              b.uri(url)
                .tap(b => if (hasContentType) b else b.header("Content-Type", "application/x-www-form-urlencoded"))
                .POST(HttpRequest.BodyPublishers.ofString(RestClientUtils.formUrlEncodedBody(params.toList)))
          }
        })
        .build
    }

    for {
      req      <- request
      response <- IOResult.attempt(client.send(req, HttpResponse.BodyHandlers.ofString()))
      result   <- if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    Some(response.body()).succeed
                  } else {
                    // If we have a 404 response, we need to remove the property from datasource by setting an empty string here
                    if (response.statusCode() == 404) {
                      None.succeed
                    } else {
                      Unexpected(
                        s"Failure updating datasource with URL '${url}': code ${response.statusCode()}: ${response.body()}"
                      ).fail
                    }
                  }
    } yield {
      result
    }
  }
}

/**
 * A little service that allows the interpolation of a
 * string with node properties given all the relevant context:
 * - the node and its policy server infos,
 * - rudder global parameters
 */
class InterpolateNode(compiler: InterpolatedValueCompiler) {

  def compileInput(
      node:             CoreNodeFact,
      policyServer:     CoreNodeFact,
      globalPolicyMode: GlobalPolicyMode
  )(input: String): IOResult[String] = {

    // we inject some props that are useful as identity pivot (like short name)
    // accessible with for ex: ${node.properties[datasources-injected][short-hostname]}
    val injectedPropsJson = s"""{"short-hostname": ${node.fqdn.split("\\.")(0).toJson}}"""

    for {
      compiled <- compiler.compileParam(input).toIO
      injected <- GenericProperty.parseValue(injectedPropsJson).toIO
      // build interpolation context from node:
      enhanced  =
        node.modify(_.properties).using(props => NodeProperty.apply("datasources-injected", injected, None, None) +: props)
      context   = ParamInterpolationContext(enhanced, policyServer, globalPolicyMode)
      bounded  <- compiled(context)
    } yield {
      bounded
    }
  }
}

/**
 * Service that allows to find sub-part of JSON matching a JSON
 * path as defined in: http://goessner.net/articles/JsonPath/
 */
object JsonSelect {

  /*
   * Configuration for json path:
   * - always return list,
   * - We don't want "SUPPRESS_EXCEPTIONS" because null are returned
   *   in place => better to IOResult it.
   * - We don't want ALWAYS_RETURN_LIST, because it blindly add an array
   *   around the value, even if the value is already an array.
   */
  val config: Configuration = Configuration.builder.build()

  /*
   * Return the selection corresponding to path from the string.
   * Fails on bad json or bad path.
   *
   * Always return a list with normalized outputs regarding
   * arrays and string quotation, see JsonPathTest for details.
   *
   * The list may be empty if 0 node matches the results.
   */
  def fromPath(path: String, json: String): IOResult[ConfigValue] = {
    for {
      p <- compilePath(path)
      j <- parse(json)
      r <- select(p, j)
    } yield {
      r
    }
  }

  ///                                                       ///
  /// implementation logic - protected visibility for tests ///
  ///                                                       ///

  protected[datasources] def parse(json: String): IOResult[DocumentContext] = {
    IOResult.attempt(JsonPath.using(config).parse(json))
  }

  /*
   * Some remarks:
   * - just a name "foo" is interpreted as "$.foo"
   * - If path is empty, replace it by "$" or the path compilation fails,
   *   an empty path means accepting the whole json
   */
  protected[datasources] def compilePath(path: String): IOResult[JsonPath] = {
    val effectivePath = if (path.isEmpty()) "$" else path
    IOResult.attempt(JsonPath.compile(effectivePath))
  }

  /*
   * not exposed to user due to risk to not use the correct config
   */
  protected[datasources] def select(path: JsonPath, json: DocumentContext): IOResult[ConfigValue] = {

    // I didn't find any other way to do that:
    // - trying to parse as Any, then find back the correct JSON type
    //   lead to a mess of quoted strings
    // - just parsing as JSONAware fails on string, int, etc.

    // we need to special case String to avoid double-quoting it
    def parseOneElem(x: Any): PureResult[ConfigValue] = {
      x match {
        case x: String =>
          Right(x.toConfigValue)
        case x =>
          // be careful here, other things than NO_COMPRESS, like MAX_COMPRESSION, means "not valid json"
          val json = JSONValue.toJSONString(x, JSONStyle.NO_COMPRESS)
          GenericProperty.parseValue(json)
      }
    }

    for {
      jsonValue <- ZIO
                     .attempt(json.read[JSONArray](path))
                     .catchSome { case _: ClassCastException => ZIO.attempt(json.read[Any](path)) }
                     .mapError(ex => SystemError(s"Error when trying to get path '${path.getPath}': ${ex.getMessage}", ex))
      // we want to special process the case where the list has only one value to let the
      // user access them directly WITHOUT having to lift it from the array.
      // The case with no data is considered to be "".
      // And when we have and array of several elements, we need to parse it as a JSON array
      res       <- (jsonValue match {
                     case x: JSONArray =>
                       x.size match {
                         case 0 =>
                           Right("".toConfigValue)
                         // JSONPath is horrible. Don't touch that without double checking that all unit tests pass. See #19863
                         case 1 =>
                           parseOneElem(x.get(0))
                         case _ =>
                           GenericProperty.parseValue(x.toJSONString)
                       }
                     case x =>
                       parseOneElem(x)
                   }).toIO
    } yield {
      res
    }
  }

}
