package com.decentralchain.utils

import com.decentralchain.api.http.DebugApiRoute
import com.typesafe.config.{Config, ConfigFactory, ConfigRenderOptions}
import play.api.libs.json.Json

object SystemInformationReporter extends ScorexLogging {
  private[utils] def renderForLogs(config: Config): String = {
    val resolved = config.resolve()
    val orig     = Seq(
      "dcc",
      "metrics"
    ).foldLeft(ConfigFactory.empty()) { case (r, path) => r.withFallback(resolved.withOnlyPath(path)) }

    val configForLogs = Seq(
      "dcc.custom.genesis",
      "metrics.influx-db"
    ).foldLeft(orig)(_.withoutPath(_))

    val json = configForLogs.root.render(ConfigRenderOptions.concise().setJson(true))
    Json.stringify(DebugApiRoute.redactSecrets(Json.parse(json)))
  }

  def report(config: Config): Unit = {
    val logInfo: Seq[(String, Any)] = Seq(
      "Available processors" -> Runtime.getRuntime.availableProcessors,
      "Max memory available" -> Runtime.getRuntime.maxMemory
    ) ++ Seq(
      "os.name",
      "os.version",
      "os.arch",
      "java.version",
      "java.vendor",
      "java.home",
      "java.class.path",
      "user.dir",
      "sun.net.inetaddr.ttl",
      "sun.net.inetaddr.negative.ttl",
      "networkaddress.cache.ttl",
      "networkaddress.cache.negative.ttl"
    ).map { x =>
      x -> System.getProperty(x)
    } ++ Seq(
      "Configuration" -> renderForLogs(config)
    )

    log.debug(logInfo.map { case (n, v) => s"$n: $v" }.mkString("\n"))
  }
}
