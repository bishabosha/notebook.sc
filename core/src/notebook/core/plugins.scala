package notebook.core

/** Shared plugin vocabulary (TODO §8). A plugin is a pre-linked ES module
  * served at `/plugins/<pluginId>/main.js`; renderers are addressed by kind
  * `"<pluginId>/<name>"` — the id picks the bundle, the name is passed to
  * the bundle (`ctx.kind`) so one bundle can serve several kinds.
  */
object Plugins:

  /** Plugin ids double as URL path segments and directory names: lowercase,
    * no dots/slashes — nothing that could escape `/plugins/`.
    */
  val IdPattern = "[a-z0-9][a-z0-9_-]{0,63}"
  private val NamePattern = "[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"

  def validId(id: String): Boolean = id.matches(IdPattern)

  /** Split a kind into (pluginId, name); None when malformed. */
  def parseKind(kind: String): Option[(String, String)] =
    kind.indexOf('/') match
      case -1 => None
      case i  =>
        val (id, name) = (kind.substring(0, i), kind.substring(i + 1))
        if validId(id) && name.matches(NamePattern) then Some((id, name)) else None

  /** The URL the frontend imports a kind's bundle from. */
  def moduleUrl(pluginId: String): String = s"/plugins/$pluginId/main.js"

  /** Accepts any well-formed JSON document (RFC 8259; shape is the
    * plugin's contract, not ours) — the gate for payloads and widget values
    * crossing into the host. Hand-rolled because jsoniter's `skip()` only
    * balances brackets (it accepts `{r:1}`).
    */
  def isJson(s: String): Boolean = JsonCheck(s).document()

  private final class JsonCheck(s: String):
    private var i = 0
    private var depth = 0

    def document(): Boolean =
      ws()
      value() && { ws(); i == s.length }

    private def ws(): Unit =
      while i < s.length && (s(i) == ' ' || s(i) == '\n' || s(i) == '\r' || s(i) == '\t') do i += 1

    private def lit(word: String): Boolean =
      s.startsWith(word, i) && { i += word.length; true }

    private def value(): Boolean =
      if i >= s.length then false
      else
        s(i) match
          case '{' => nested(obj())
          case '[' => nested(arr())
          case '"' => str()
          case 't' => lit("true")
          case 'f' => lit("false")
          case 'n' => lit("null")
          case _   => num()

    private def nested(body: => Boolean): Boolean =
      depth += 1
      val ok = depth <= 512 && body
      depth -= 1
      ok

    private def obj(): Boolean =
      i += 1
      ws()
      if i < s.length && s(i) == '}' then { i += 1; true }
      else
        var ok = true
        var more = true
        while ok && more do
          ws()
          ok = i < s.length && s(i) == '"' && str() && { ws(); i < s.length && s(i) == ':' } && {
            i += 1; ws(); value()
          }
          if ok then
            ws()
            if i < s.length && s(i) == ',' then i += 1
            else if i < s.length && s(i) == '}' then { i += 1; more = false }
            else ok = false
        ok

    private def arr(): Boolean =
      i += 1
      ws()
      if i < s.length && s(i) == ']' then { i += 1; true }
      else
        var ok = true
        var more = true
        while ok && more do
          ws()
          ok = value()
          if ok then
            ws()
            if i < s.length && s(i) == ',' then i += 1
            else if i < s.length && s(i) == ']' then { i += 1; more = false }
            else ok = false
        ok

    private def str(): Boolean =
      i += 1
      var ok = true
      var closed = false
      while ok && !closed do
        if i >= s.length then ok = false
        else
          val c = s(i)
          if c == '"' then { closed = true; i += 1 }
          else if c < ' ' then ok = false
          else if c == '\\' then
            if i + 1 >= s.length then ok = false
            else
              s(i + 1) match
                case '"' | '\\' | '/' | 'b' | 'f' | 'n' | 'r' | 't' => i += 2
                case 'u' =>
                  ok = i + 6 <= s.length && s.substring(i + 2, i + 6).forall(h =>
                    h.isDigit || (h >= 'a' && h <= 'f') || (h >= 'A' && h <= 'F')
                  )
                  i += 6
                case _ => ok = false
          else i += 1
      ok

    private def num(): Boolean =
      val start = i
      def digits(): Int =
        val from = i
        while i < s.length && s(i) >= '0' && s(i) <= '9' do i += 1
        i - from
      if i < s.length && s(i) == '-' then i += 1
      val intStart = i
      val n = digits()
      if n == 0 || (n > 1 && s(intStart) == '0') then false
      else
        var ok = true
        if i < s.length && s(i) == '.' then
          i += 1
          ok = digits() > 0
        if ok && i < s.length && (s(i) == 'e' || s(i) == 'E') then
          i += 1
          if i < s.length && (s(i) == '+' || s(i) == '-') then i += 1
          ok = digits() > 0
        ok && i > start
