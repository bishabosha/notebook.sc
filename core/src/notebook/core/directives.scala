package notebook.core

/** Minimal parser for scala-cli style `//> using` directives found at the top
  * of code cells. Library dependencies declared this way are resolved with
  * Coursier by the server and added to the kernel and presentation-compiler
  * classpaths.
  */
object UsingDirectives:

  final case class Directive(key: String, values: Vector[String])

  private val depKeys = Set("dep", "deps", "lib", "libs", "dependency", "dependencies")

  def parse(source: String): Vector[Directive] =
    source.linesIterator
      .map(_.trim)
      .filter(_.startsWith("//>"))
      .flatMap { line =>
        val rest = line.stripPrefix("//>").trim
        if !rest.startsWith("using") then None
        else
          tokenize(rest.stripPrefix("using").trim) match
            case key +: values => Some(Directive(key, values))
            case _             => None
      }
      .toVector

  /** Dependency coordinates (`org::name::version` scala-cli style) declared in `source`. */
  def dependencies(source: String): Vector[String] =
    parse(source).filter(d => depKeys(d.key)).flatMap(_.values).distinct

  def allDependencies(cells: Iterable[Cell]): Vector[String] =
    cells.iterator
      .filter(_.kind == CellKind.Code)
      .flatMap(c => dependencies(c.source))
      .toVector
      .distinct

  /** Workspace Scala version override (`//> using scala 3.9.0-RC1-...-NIGHTLY`
    * or `//> using scala nightly`); the first directive found wins.
    */
  def scalaVersion(cells: Iterable[Cell]): Option[String] =
    cells.iterator
      .filter(_.kind == CellKind.Code)
      .flatMap(c => parse(c.source))
      .collectFirst { case Directive("scala", values) if values.nonEmpty => values.head }

  /** Extra scalac flags from `//> using option(s) ...`, in cell order. */
  def scalacOptions(cells: Iterable[Cell]): Vector[String] =
    cells.iterator
      .filter(_.kind == CellKind.Code)
      .flatMap(c => parse(c.source))
      .collect { case Directive("option" | "options", values) => values }
      .flatten
      .toVector
      .distinct

  private def tokenize(s: String): Vector[String] =
    val out = Vector.newBuilder[String]
    var i = 0
    while i < s.length do
      while i < s.length && s(i).isWhitespace do i += 1
      if i < s.length then
        if s(i) == '"' then
          val end = s.indexOf('"', i + 1)
          val stop = if end < 0 then s.length else end
          out += s.substring(i + 1, stop)
          i = stop + 1
        else
          val start = i
          while i < s.length && !s(i).isWhitespace do i += 1
          out += s.substring(start, i)
    out.result().filter(_.nonEmpty)
