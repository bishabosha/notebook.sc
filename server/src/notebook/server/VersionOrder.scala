package notebook.server

/** Pragmatic semantic-version ordering: `maj.min.patch[-suffix]`.
  *
  *   - the numeric core compares segment-wise, numerically (2.10.0 > 2.9.1)
  *   - a release outranks any pre-release of the same core (1.0.0 > 1.0.0-RC2)
  *   - suffixes compare token-wise, alternating alpha/numeric runs: numeric
  *     tokens compare numerically (RC10 > RC9), alpha tokens alphabetically
  *     (M1 < RC1), and numeric sorts below alpha as in semver
  */
object VersionOrder:

  given ordering: Ordering[String] = (a, b) => compare(a, b)

  def compare(a: String, b: String): Int =
    val (coreA, sufA) = split(a)
    val (coreB, sufB) = split(b)
    val coreCmp = compareCores(coreA, coreB)
    if coreCmp != 0 then coreCmp
    else if sufA.isEmpty && sufB.isEmpty then 0
    else if sufA.isEmpty then 1 // release > pre-release
    else if sufB.isEmpty then -1
    else compareTokens(tokenize(sufA), tokenize(sufB))

  private def split(v: String): (Vector[Long], String) =
    val core = v.takeWhile(c => c.isDigit || c == '.')
    val suffix = v.drop(core.length).dropWhile(c => c == '-' || c == '.' || c == '+' || c == '_')
    val nums = core.split('.').toVector.filter(_.nonEmpty).map(s => BigInt(s).min(Long.MaxValue).toLong)
    (nums, suffix)

  private def compareCores(a: Vector[Long], b: Vector[Long]): Int =
    a.zipAll(b, 0L, 0L)
      .collectFirst { case (x, y) if x != y => x.compare(y) }
      .getOrElse(0)

  private enum Token:
    case Num(value: Long)
    case Alpha(value: String)

  private def tokenize(s: String): Vector[Token] =
    val out = Vector.newBuilder[Token]
    var i = 0
    while i < s.length do
      val c = s(i)
      if c.isDigit then
        val start = i
        while i < s.length && s(i).isDigit do i += 1
        out += Token.Num(BigInt(s.substring(start, i)).min(Long.MaxValue).toLong)
      else if c.isLetter then
        val start = i
        while i < s.length && s(i).isLetter do i += 1
        out += Token.Alpha(s.substring(start, i).toLowerCase)
      else i += 1 // separator
    out.result()

  private def compareTokens(a: Vector[Token], b: Vector[Token]): Int =
    val cmp = a.zip(b).collectFirst {
      case (Token.Num(x), Token.Num(y)) if x != y     => x.compare(y)
      case (Token.Alpha(x), Token.Alpha(y)) if x != y => x.compare(y)
      case (Token.Num(_), Token.Alpha(_))             => -1 // numeric < alpha (semver)
      case (Token.Alpha(_), Token.Num(_))             => 1
    }
    cmp.getOrElse(a.length.compare(b.length))
