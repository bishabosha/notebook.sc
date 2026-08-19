package notebook.ui

import scala.concurrent.Future
import scala.util.{Failure, Success}
import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport
import scala.scalajs.js.JSConverters.*
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

import com.raquo.laminar.api.L.*
import org.scalajs.dom

import notebook.core.*

/** The vendored single-file CodeMirror 6 bundle (see ui/vendor/README.md),
  * served at /vendor/codemirror.js. Accessed dynamically; the typed surface
  * lives in [[Editor]].
  */
@js.native
@JSImport("/vendor/codemirror.js", JSImport.Namespace)
private object CMBundle extends js.Object

/** CodeMirror editor for code cells: Scala syntax highlighting plus
  * presentation-compiler features — error squiggles (linter), completions
  * (autocompletion override) and hovers (hoverTooltip) — all backed by the
  * server API.
  */
object Editor:

  private lazy val cm = CMBundle.asInstanceOf[js.Dynamic]

  final class Handle(private[Editor] val view: js.Dynamic):
    def source: String = view.state.doc.toString.asInstanceOf[String]
    def hasFocus: Boolean = view.hasFocus.asInstanceOf[Boolean]
    /** Replace the whole document (external change, e.g. from the server). */
    def setSource(text: String): Unit =
      if source != text then
        view.dispatch(
          js.Dynamic.literal(
            changes = js.Dynamic.literal(
              from = 0,
              to = view.state.doc.length,
              insert = text
            )
          )
        )
    def destroy(): Unit = view.destroy()

  def create(
      parent: dom.Element,
      cellId: CellId,
      initialSource: String,
      sourceVar: Var[String],
      onRun: () => Unit,
      onBlur: String => Unit
  ): Handle =
    val runBinding = js.Dynamic.literal(
      key = "Ctrl-Enter",
      mac = "Cmd-Enter",
      run = ((_: js.Dynamic) => { onRun(); true }): js.Function1[js.Dynamic, Boolean]
    )

    val updateListener = cm.EditorView.updateListener.of {
      ((update: js.Dynamic) => {
        if update.docChanged.asInstanceOf[Boolean] then
          sourceVar.set(update.state.doc.toString.asInstanceOf[String])
        if update.focusChanged.asInstanceOf[Boolean]
          && !update.view.hasFocus.asInstanceOf[Boolean]
        then onBlur(update.state.doc.toString.asInstanceOf[String])
      }): js.Function1[js.Dynamic, Unit]
    }

    val extensions = js.Array[js.Any](
      // MUST precede basicSetup: earlier keymaps win in CodeMirror, and the
      // default keymap binds Mod-Enter to insertBlankLine, which would
      // swallow the run shortcut.
      cm.keymap.of(js.Array[js.Any](runBinding)),
      cm.basicSetup,
      // Render completion/hover/lint tooltips in a body-level container.
      // Left inside the editor DOM, CodeMirror can fall back from fixed to
      // absolute positioning (readMeasure's makeAbsolute check), and the
      // cell's `overflow: hidden` then clips the popup to the cell height.
      cm.tooltips(js.Dynamic.literal(position = "fixed", parent = dom.document.body)),
      cm.StreamLanguage.define(directiveAwareScala),
      cm.keymap.of(js.Array[js.Any](cm.indentWithTab)),
      cm.autocompletion(js.Dynamic.literal("override" -> js.Array(completionSource(cellId)))),
      cm.linter(lintSource(cellId), js.Dynamic.literal(delay = 600)),
      cm.hoverTooltip(hoverSource(cellId)),
      updateListener
    )
    if dom.window.matchMedia("(prefers-color-scheme: dark)").matches then
      extensions.push(cm.oneDark)

    val view = js.Dynamic.newInstance(cm.EditorView)(
      js.Dynamic.literal(doc = initialSource, parent = parent, extensions = extensions)
    )
    Handle(view)

  /** The legacy Scala mode sees `//> using ...` as a plain comment; this
    * wrapper tokenizes directive lines properly (marker → meta, `using` →
    * keyword, key → definition, values → string/atom) and delegates
    * everything else to the Scala mode.
    */
  private lazy val directiveAwareScala: js.Dynamic =
    val base = cm.scala
    // phases: -1 not in directive; 0 expect marker; 1 expect `using`; 2 expect key; 3 values
    js.Dynamic.literal(
      name = "scala",
      startState = ((indentUnit: js.Any) =>
        js.Dynamic.literal(base = base.startState(indentUnit), phase = -1)
      ): js.Function1[js.Any, js.Dynamic],
      copyState = ((st: js.Dynamic) =>
        val baseCopy =
          if js.typeOf(base.copyState) == "function" then base.copyState(st.base) else st.base
        js.Dynamic.literal(base = baseCopy, phase = st.phase)
      ): js.Function1[js.Dynamic, js.Dynamic],
      token = ((stream: js.Dynamic, st: js.Dynamic) =>
        if stream.sol().asInstanceOf[Boolean] then
          st.phase = if stream.`match`(js.RegExp("""^\s*//>"""), false) != null then 0 else -1
        val phase = st.phase.asInstanceOf[Int]
        if phase < 0 then base.token(stream, st.base)
        else if phase == 0 then
          stream.`match`(js.RegExp("""^\s*//>"""))
          st.phase = 1
          "meta"
        else if stream.eatSpace().asInstanceOf[Boolean] then null
        else if phase == 1 then
          if stream.`match`(js.RegExp("^using\\b")) != null then
            st.phase = 2
            "keyword"
          else
            stream.skipToEnd()
            "comment"
        else if phase == 2 then
          stream.`match`(js.RegExp("^\\S+"))
          st.phase = 3
          "def"
        else if stream.`match`(js.RegExp("^\"[^\"]*\"?")) != null then "string"
        else
          stream.`match`(js.RegExp("^\\S+"))
          "atom"
      ): js.Function2[js.Dynamic, js.Dynamic, js.Any],
      indent = ((st: js.Dynamic, textAfter: js.Any, cx: js.Any) =>
        if js.typeOf(base.indent) == "function" then base.indent(st.base, textAfter, cx)
        else js.undefined
      ): js.Function3[js.Dynamic, js.Any, js.Any, js.Any],
      languageData = base.languageData
    )

  // --- async sources backed by the presentation compiler ---

  private val depDirective = """^(\s*//>\s*using\s+(?:dep|deps|lib|libs|dependency|dependencies)\s+"?)([^"\s]*)$""".r
  // session-lifetime cache of index answers so reopening a popup is instant
  private val depCache = scala.collection.mutable.Map.empty[String, DepCompleteResponse]
  private val depInflight = scala.collection.mutable.Set.empty[String]

  private def depResult(coordStart: Int, resp: DepCompleteResponse): js.Any =
    js.Dynamic.literal(
      from = coordStart + resp.from,
      // boost pins the server's ordering (semver, newest first for versions) —
      // CodeMirror would otherwise re-rank alphabetically
      options = resp.completions.zipWithIndex.map { (c, i) =>
        js.Dynamic.literal(label = c, `type` = "namespace", boost = (99 - i).max(-99))
      }.toJSArray,
      // keep the popup open while the coordinate grows
      validFor = js.RegExp("""^[^\s"]*$""")
    )
  private val usingKey = """^\s*//>\s*using\s+([\w-]*)$""".r
  private val directiveKeys =
    Vector("dep", "scala", "platform", "option", "options", "jvm", "javaOpt", "resourceDir", "file")

  private def completionSource(cellId: CellId): js.Function1[js.Dynamic, js.Any] =
    (context: js.Dynamic) => {
      val word = context.matchBefore(js.RegExp("[A-Za-z0-9_]*"))
      val text = context.state.doc.toString.asInstanceOf[String]
      val pos = context.pos.asInstanceOf[Int]
      val explicit = context.explicit.asInstanceOf[Boolean]
      val from = if word == null then pos else word.from.asInstanceOf[Int]
      val emptyWord = from == pos
      val afterDot = from > 0 && text.charAt(from - 1) == '.'
      val line = context.state.doc.lineAt(pos)
      val lineFrom = line.from.asInstanceOf[Int]
      val upToCursor = line.text.asInstanceOf[String].substring(0, pos - lineFrom)
      upToCursor match
        // dependency helper: index-backed org/artifact/version completion.
        // Cold index queries can take seconds, and CodeMirror shows nothing
        // for a pending source — so cached answers return instantly, and a
        // miss shows a "searching index…" placeholder right away and reopens
        // the completion when the answer arrives.
        case depDirective(prefix, partial) if partial.nonEmpty || explicit =>
          depCache.get(partial) match
            case Some(resp) => depResult(lineFrom + prefix.length, resp)
            case None =>
              if !depInflight.contains(partial) then
                depInflight += partial
                val view = context.view
                ApiClient.completeDep(partial).onComplete {
                  case Success(resp) =>
                    depInflight -= partial
                    if depCache.size > 300 then depCache.clear()
                    depCache(partial) = resp
                    if view != null && !js.isUndefined(view) then cm.startCompletion(view)
                  case Failure(_) => depInflight -= partial
                }
              js.Dynamic.literal(
                from = pos,
                filter = false,
                options = js.Array[js.Any](
                  js.Dynamic.literal(
                    label = "searching index…",
                    `type` = "text",
                    apply = ((_: js.Any, _: js.Any, _: js.Any, _: js.Any) => ()): js.Function4[js.Any, js.Any, js.Any, js.Any, Unit]
                  )
                )
              ): js.Any
        case usingKey(partial) if partial.nonEmpty || explicit =>
          js.Dynamic.literal(
            from = pos - partial.length,
            options = directiveKeys.map(k => js.Dynamic.literal(label = k, `type` = "keyword")).toJSArray
          ): js.Any
        case _ =>
          completeWithCompiler(cellId, text, pos, from, emptyWord, explicit, afterDot)
    }

  private def completeWithCompiler(
      cellId: CellId,
      text: String,
      pos: Int,
      from: Int,
      emptyWord: Boolean,
      explicit: Boolean,
      afterDot: Boolean
  ): js.Any =
    if emptyWord && !explicit && !afterDot then null
    else
      ApiClient
        .complete(cellId, text, pos)
        .map { resp =>
          js.Dynamic.literal(
            from = from,
            options = resp.items.map { item =>
              js.Dynamic.literal(
                label = item.insert,
                detail = signatureOf(item),
                `type` = cmKind(item.kind)
              )
            }.toJSArray
          ): js.Any
        }
        .recover { case _ => null: js.Any }
        .toJSPromise

  private def lintSource(cellId: CellId): js.Function1[js.Dynamic, js.Any] =
    (view: js.Dynamic) => {
      val text = view.state.doc.toString.asInstanceOf[String]
      ApiClient
        .diagnostics(cellId, text)
        .map { resp =>
          resp.items.map { d =>
            val to = if d.to > d.from then d.to else (d.from + 1).min(text.length)
            js.Dynamic.literal(
              from = d.from,
              to = to.max(d.from),
              severity = d.severity,
              message = d.message
            )
          }.toJSArray: js.Any
        }
        .recover { case _ => js.Array[js.Any](): js.Any }
        .toJSPromise
    }

  private def hoverSource(cellId: CellId): js.Function3[js.Dynamic, Int, Int, js.Any] =
    (view: js.Dynamic, pos: Int, _side: Int) => {
      val text = view.state.doc.toString.asInstanceOf[String]
      ApiClient
        .hover(cellId, text, pos)
        .map {
          case HoverResponse(Some(content)) if content.nonEmpty =>
            js.Dynamic.literal(
              pos = pos,
              create = ((_: js.Dynamic) => {
                val el = dom.document.createElement("div")
                el.setAttribute("class", "nb-hover")
                el.textContent = content
                js.Dynamic.literal(dom = el)
              }): js.Function1[js.Dynamic, js.Any]
            ): js.Any
          case _ => null: js.Any
        }
        .recover { case _ => null: js.Any }
        .toJSPromise
    }

  /** e.g. label "toUpperCase(): String", insert "toUpperCase" -> ": String" tail as detail. */
  private def signatureOf(item: CompletionItem): String =
    if item.label.startsWith(item.insert) then item.label.stripPrefix(item.insert)
    else if item.detail.nonEmpty then item.detail
    else item.label

  private def cmKind(kind: String): String = kind.toLowerCase match
    case "method" | "function"          => "method"
    case "field" | "value" | "variable" => "variable"
    case "class" | "struct"             => "class"
    case "interface"                    => "interface"
    case "module"                       => "namespace"
    case "enum" | "enummember"          => "enum"
    case "keyword"                      => "keyword"
    case "property"                     => "property"
    case _                              => "text"
