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

  /** Libraries the kernel itself provides: `notebook-api` (its copy is the
    * one that makes widgets live) and `proper-columns` (a kernel
    * dependency, rendered natively). A worksheet's `//> using dep` on them — there for scala-cli and
    * other tools — is not resolved here: a second copy on the cell classpath
    * would only shadow or clash with the kernel's own. This also lets a
    * worksheet open before the artifacts are published anywhere.
    */
  def isHostProvided(coord: String): Boolean =
    coord.split(":").filter(_.nonEmpty).toList match
      case "io.github.bishabosha" :: ("notebook-api" | "proper-columns") :: _ => true
      case _                                                                  => false

  def resolve(coords: Seq[String]): Seq[Path] =
    val deps = coords.filterNot(isHostProvided).flatMap(parse)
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
        // the kernel's own (newer) stdlib is canonical; a dependency's
        // transitive scala3-library/scala-library must not ride along — two
        // stdlibs on one classpath breaks TASTy reading and pollutes every
        // compile with "package scala contains object and package with same
        // name: caps"
        .filterNot { p =>
          val n = p.getFileName.toString
          n.startsWith("scala3-library_3-") || n.startsWith("scala-library-")
        }

  /** Index-backed coordinate completion (the machinery behind `cs
    * complete-dep`): org prefixes, artifact names — with `_3`/platform
    * suffixes elided for `::` inputs — and versions.
    */
  // `org:name:<partial>` or `org::name:<partial>` — the version segment
  private val versionQuery = """^[^:]+::?[^:]+:[^:]*$""".r

  def completeDep(input: String, scalaVersion: String): (Int, Vector[String]) =
    try
      val result = coursierapi.Complete
        .create()
        .addRepositories(coursierapi.Repository.ivy2Local())
        .withScalaVersion(scalaVersion)
        .withInput(input)
        .complete()
      val completions = result.getCompletions.asScala.toVector
      val ordered =
        if versionQuery.matches(input) then completions.sorted(using VersionOrder.ordering.reverse)
        else completions
      (result.getFrom, ordered)
    catch case scala.util.control.NonFatal(_) => (0, Vector.empty)

  /** Latest known release of a coordinate (highest completion that looks like
    * a plain release version), for outdated-dependency warnings.
    */
  def latestVersion(org: String, name: String, crossed: Boolean, scalaVersion: String): Option[String] =
    val sep = if crossed then "::" else ":"
    // the version segment is always separated by a single colon, even for `::`
    // artifacts; completeDep returns versions newest-first
    val (_, versions) = completeDep(s"$org$sep$name:", scalaVersion)
    val stable = versions.filter(_.matches("""\d+(\.\d+)*"""))
    stable.headOption.orElse(versions.headOption)

  /** The scala runtime jars every cell and the presentation compiler need. */
  def scalaRuntime(scalaVersion: String): Seq[Path] =
    fetchArtifact("org.scala-lang", "scala3-library_3", scalaVersion)

  /** Scala 3 nightlies are published here, not to Maven Central. */
  private val nightlyRepo =
    coursierapi.MavenRepository.of("https://repo.scala-lang.org/artifactory/maven-nightlies")

  def fetchArtifact(org: String, name: String, version: String): Seq[Path] =
    coursierapi.Fetch
      .create()
      .addRepositories(coursierapi.Repository.ivy2Local(), nightlyRepo)
      .addDependencies(coursierapi.Dependency.of(org, name, version))
      .fetch()
      .asScala
      .toSeq
      .map(_.toPath)

  /** `//> using scala <version>` toolchain artifacts. */
  def scalaCompiler(version: String): Seq[Path] =
    fetchArtifact("org.scala-lang", "scala3-compiler_3", version)
  def presentationCompiler(version: String): Seq[Path] =
    fetchArtifact("org.scala-lang", "scala3-presentation-compiler_3", version)

  /** `//> using scala nightly`: the newest NIGHTLY compiler, from the
    * scala-lang nightly repository (Central only has stale pre-2026 ones).
    */
  def latestNightly(scalaVersion: String): Option[String] =
    try
      val result = coursierapi.Complete
        .create()
        .addRepositories(nightlyRepo)
        .withScalaVersion(scalaVersion)
        .withInput("org.scala-lang:scala3-compiler_3:")
        .complete()
      result.getCompletions.asScala.toVector
        .filter(_.endsWith("NIGHTLY"))
        .maxOption(using VersionOrder.ordering)
    catch case scala.util.control.NonFatal(_) => None
