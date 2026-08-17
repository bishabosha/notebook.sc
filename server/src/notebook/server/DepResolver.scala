package notebook.server

import java.nio.file.Path

import scala.jdk.CollectionConverters.*

/** Resolves library coordinates from `//> using dep` directives with Coursier
  * (via the pure-Java coursier interface). Accepts scala-cli style coordinates:
  * `org::name:version` (binary cross), `org::name::version` (treated the
  * same here) and `org:name:version` (java).
  */
object DepResolver:

  private val ScalaBinary = "3"

  def parse(coord: String): Option[coursierapi.Dependency] =
    val parts = coord.split(":").filter(_.nonEmpty)
    val crossed = coord.contains("::")
    parts match
      case Array(org, name, version) =>
        val artifact = if crossed then s"${name}_$ScalaBinary" else name
        Some(coursierapi.Dependency.of(org, artifact, version))
      case _ => None

  def resolve(coords: Seq[String]): Seq[Path] =
    val deps = coords.flatMap(parse)
    if deps.isEmpty then Seq.empty
    else
      coursierapi.Fetch
        .create()
        .addRepositories(coursierapi.Repository.ivy2Local())
        .addDependencies(deps*)
        .fetch()
        .asScala
        .toSeq
        .map(_.toPath)

  /** The scala runtime jars every cell and the presentation compiler need. */
  def scalaRuntime(scalaVersion: String): Seq[Path] =
    coursierapi.Fetch
      .create()
      .addDependencies(coursierapi.Dependency.of("org.scala-lang", "scala3-library_3", scalaVersion))
      .fetch()
      .asScala
      .toSeq
      .map(_.toPath)
