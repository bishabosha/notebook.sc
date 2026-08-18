package notebook.server

import notebook.core.Diag

/** In-cell squiggles for `//> using` directive problems: unsupported keys,
  * missing values, and toolchain-resolution failures (which would otherwise
  * fail silently in the server log while cells break confusingly downstream).
  */
object DirectiveDiagnostics:

  private val depKeys = Set("dep", "deps", "lib", "libs", "dependency", "dependencies")
  private val supportedKeys = depKeys ++ Set("scala", "option", "options")

  private val usingLine = """^(\s*//>\s*using\s+)([\w.-]+)(.*)$""".r

  /** Pure: `scalaError` is (requested version token, message) when the last
    * `using scala` resolution failed; `depsError` the message when the last
    * dependency resolution failed.
    */
  def check(
      source: String,
      scalaError: Option[(String, String)],
      depsError: Option[String]
  ): Vector[Diag] =
    val out = Vector.newBuilder[Diag]
    var offset = 0
    for line <- source.linesWithSeparators do
      line.stripLineEnd match
        case usingLine(prefix, key, rest) =>
          val keyFrom = offset + prefix.length
          if !supportedKeys(key) then
            out += Diag(
              keyFrom,
              keyFrom + key.length,
              "warning",
              s"unsupported directive '$key' — supported: dep, scala, option(s)"
            )
          else
            val values = DepWarnings.tokensWithOffsets(rest)
            if values.isEmpty then
              out += Diag(keyFrom, keyFrom + key.length, "warning", s"'$key' directive needs a value")
            else if key == "scala" then
              val (token, col) = values.head
              val from = keyFrom + key.length + col
              scalaError.filter(_._1 == token).foreach { (_, message) =>
                out += Diag(from, from + token.length, "error", message)
              }
            else if depKeys(key) then
              depsError.foreach { message =>
                values.foreach { (token, col) =>
                  val coord = token.stripPrefix("\"").stripSuffix("\"")
                  val artifact = coord.split(":").filter(_.nonEmpty).headOption.getOrElse(coord)
                  // attribute to the failing coordinate when the message names
                  // it; otherwise mark every dep coordinate
                  val mentioned = message.contains(artifact) ||
                    coord.split(":").filter(_.nonEmpty).exists(p => p.nonEmpty && message.contains(p))
                  if mentioned then
                    val from = keyFrom + key.length + col
                    out += Diag(from, from + token.length, "error", message)
                }
              }
        case _ => ()
      offset += line.length
    // deps error that matched no specific coordinate: mark the first dep directive
    val result = out.result()
    depsError match
      case Some(message) if !result.exists(_.severity == "error") =>
        firstDepSpan(source) match
          case Some((from, to)) => result :+ Diag(from, to, "error", message)
          case None             => result
      case _ => result

  private def firstDepSpan(source: String): Option[(Int, Int)] =
    var offset = 0
    var found: Option[(Int, Int)] = None
    val lines = source.linesWithSeparators
    while lines.hasNext && found.isEmpty do
      val line = lines.next()
      line.stripLineEnd match
        case usingLine(prefix, key, rest) if depKeys(key) =>
          DepWarnings.tokensWithOffsets(rest).headOption.foreach { (token, col) =>
            val from = offset + prefix.length + key.length + col
            found = Some((from, from + token.length))
          }
        case _ => ()
      offset += line.length
    found
