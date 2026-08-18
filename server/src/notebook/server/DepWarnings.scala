package notebook.server

import scala.collection.concurrent.TrieMap

import notebook.core.Diag

/** Outdated-dependency warnings, scala-cli style: each `//> using dep`
  * coordinate in a cell gets a warning squiggle when a newer release exists.
  * Latest-version lookups are cached (coursier also caches the underlying
  * metadata on disk).
  */
object DepWarnings:

  private val TtlMillis = 10 * 60 * 1000L
  private val cache = TrieMap.empty[String, (Long, Option[String])]

  private val directiveLine =
    """^(\s*//>\s*using\s+(?:dep|deps|lib|libs|dependency|dependencies)\s+)(.*)$""".r

  def check(source: String, scalaVersion: String): Vector[Diag] =
    val out = Vector.newBuilder[Diag]
    var offset = 0
    for line <- source.linesWithSeparators do
      val content = line.stripLineEnd
      content match
        case directiveLine(prefix, rest) =>
          for (token, col) <- tokensWithOffsets(rest) do
            val coord = token.stripPrefix("\"").stripSuffix("\"")
            parseCoordinate(coord).foreach { (org, name, crossed, version) =>
              latestCached(org, name, crossed, scalaVersion) match
                case Some(latest) if isNewer(latest, version) =>
                  val from = offset + prefix.length + col
                  out += Diag(
                    from = from,
                    to = from + token.length,
                    severity = "warning",
                    message = s"$org${if crossed then "::" else ":"}$name is outdated: newest is $latest"
                  )
                case _ => ()
            }
        case _ => ()
      offset += line.length
    out.result()

  private[server] def tokensWithOffsets(s: String): Vector[(String, Int)] =
    val out = Vector.newBuilder[(String, Int)]
    var i = 0
    while i < s.length do
      while i < s.length && s(i).isWhitespace do i += 1
      if i < s.length then
        val start = i
        if s(i) == '"' then
          i += 1
          while i < s.length && s(i) != '"' do i += 1
          if i < s.length then i += 1
        else while i < s.length && !s(i).isWhitespace do i += 1
        out += ((s.substring(start, i), start))
    out.result()

  /** `org::name:version` / `org::name::version` / `org:name:version`. */
  private def parseCoordinate(coord: String): Option[(String, String, Boolean, String)] =
    val crossed = coord.contains("::")
    coord.split(":").filter(_.nonEmpty) match
      case Array(org, name, version) if version.headOption.exists(_.isDigit) =>
        Some((org, name, crossed, version))
      case _ => None

  private def latestCached(org: String, name: String, crossed: Boolean, scalaVersion: String): Option[String] =
    val key = s"$org:$name:$crossed"
    val now = System.currentTimeMillis()
    cache.get(key) match
      case Some((at, latest)) if now - at < TtlMillis => latest
      case _ =>
        val latest = DepResolver.latestVersion(org, name, crossed, scalaVersion)
        cache.put(key, (now, latest))
        latest

  /** Newer per semantic-version ordering; pre-release/snapshot pins are left alone. */
  def isNewer(candidate: String, current: String): Boolean =
    if current.exists(_.isLetter) then false
    else VersionOrder.compare(candidate, current) > 0
