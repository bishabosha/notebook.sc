package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

/** JSON-RPC-style messages between the server and the kernel subprocess,
  * framed one JSON document per line over the kernel's stdio. The kernel's
  * real stdout (cell prints) is captured per evaluation and returned in
  * [[KernelResponse.Evaluated]].
  */
object KernelProtocol:

  final case class Diagnostic(message: String, line: Int, col: Int, severity: String)

  /** A programmatic widget write made from kernel code (a widget handle's
    * `set`/`press`): applied by the server after the writer's cascade, like
    * a reactive-var write, but durable (rewrites the managed cell's source).
    * `value` uses the same wire encoding as SetWidget ("+1" = button press).
    */
  /** A reactive var's current value as SON text (scala-object-notation) —
    * only for vars whose type has a `ReadWriter`. The one serialized form
    * used to persist a var, to restore it in a new kernel session, and to
    * key the cached outputs of cells that read it.
    */
  final case class VarValue(
      name: String,
      son: String,
      /** the same value in the widgets' wire encoding, for the var's control */
      wire: String = ""
  )

  /** A reactive var a cell declared: the control that edits it (as the UI's
    * widget spec — none for plain state), and the path the server must watch
    * for it, if it is an input from disk.
    */
  final case class VarDecl(name: String, control: Option[WidgetSpec] = None, watch: Option[String] = None)

  enum KernelRequest:
    case Ping
    /** Evaluate a cell. `visible` lists the cells whose bindings are in
      * scope, in notebook position order (top-most first) — the kernel
      * injects them into the compile as nested root-import layers, so the
      * nearest cell above wins name collisions; empty means unrestricted.
      * The references that actually resolved into another cell come back in
      * `dependsOn`/`usedNames` so the server can maintain the DAG.
      */
    case Eval(
        id: CellId,
        source: String,
        visible: Vector[CellId] = Vector.empty,
        /** the managed (widget) cell whose change initiated this cascade —
          * provenance for `Press.pressed` / `FormHandle.submitted`
          */
        trigger: Option[CellId] = None
    )
    /** Forget a cell's bindings (cell deleted). */
    case Invalidate(id: CellId)
    /** Seed a NOT-yet-evaluated cell's top-level imports (parse-level) so
      * cells below compile against them without the cell running — a
      * compile-scope dependency satisfied without evaluation. A later real
      * evaluation supersedes the seed.
      */
    case SeedImports(id: CellId, imports: Vector[String])
    /** Saved values for reactive vars, by name: a var declared later in
      * this session starts from its saved value instead of its initializer
      * (if the text still reads as the var's type).
      */
    case SeedVars(values: Vector[VarValue])
    /** Write a var from outside the kernel — the browser's control, or the
      * server for a watched path — in the widgets' wire encoding. Answered
      * with [[KernelResponse.VarSet]]; the server then re-runs the readers.
      */
    case SetVar(name: String, wire: String)
    /** Drop all state; next evals start from scratch. */
    case Reset
    /** Read a slice of an evaluated binding's live value — on-demand display
      * of data beyond the truncated preview. No re-evaluation happens.
      */
    case FetchSlice(id: CellId, binding: String, offset: Int, count: Int)
    /** Interrupt the in-flight evaluation of `id` (ignored if that cell is not
      * the one evaluating). A notification: no response of its own — the
      * pending Eval still gets exactly one reply, failed with "cancelled" if
      * the interrupt landed.
      */
    case Cancel(id: CellId)

  enum KernelResponse:
    case Pong
    case Ack
    /** Streamed while an Eval is in flight: a piece of the cell's stdout, sent
      * as soon as it is printed. The final Evaluated/EvalFailed still carries
      * the full aggregated stdout (for the cache).
      */
    case StdoutChunk(id: CellId, chunk: String)
    case Evaluated(
        id: CellId,
        bindings: Vector[BindingInfo],
        display: Option[DisplayValue],
        usedNames: Vector[String],
        dependsOn: Vector[CellId],
        stdout: String,
        durationMs: Long,
        /** wrapper object holding the cell's bindings — STABLE across
          * re-evaluations (`Cell_<id>`)
          */
        objectName: String,
        /** classfile output dir of this evaluation (fresh per eval) */
        outputDir: String,
        /** every importable name the cell defines: vals, defs, classes,
          * objects, enums, type aliases, givens
          */
        exports: Vector[String],
        /** declared type of the trailing-expression result, when present */
        resultType: Option[TypeInfo] = None,
        /** kernel-side compile time — network/queue latency excluded */
        compileMs: Long = 0L,
        /** kernel-side execution (class-init) time */
        execMs: Long = 0L,
        /** reactive vars whose VALUE the cell changed — the server re-runs
          * their readers after this cell's cascade
          */
        varWrites: Vector[String] = Vector.empty,
        /** non-fatal kernel findings, e.g. a write to another cell's `var`
          * that the DAG cannot see
          */
        warnings: Vector[String] = Vector.empty,
        /** every reactive var the cell wrote, including writes of an
          * unchanged value (`varWrites` lists only the changed ones) —
          * cells that asked `updated` of a var re-run on any write
          */
        varTouches: Vector[String] = Vector.empty,
        /** reactive vars the cell read through its handle (`v.get`) while
          * running: it re-runs when one of their values changes
          */
        varReads: Vector[String] = Vector.empty,
        /** reactive vars the cell asked `updated` of: it re-runs on every
          * write to one of them
          */
        varObserves: Vector[String] = Vector.empty,
        /** serialized values of the vars this evaluation declared or
          * changed (those that can be serialized)
          */
        varValues: Vector[VarValue] = Vector.empty,
        /** the vars this evaluation declared — a cell's vars are exactly
          * the ones its last evaluation declared
          */
        varDecls: Vector[VarDecl] = Vector.empty
    )
    /** Reply to SetVar: `value` is None when the var is not declared in this
      * session or the text did not fit its type.
      */
    case VarSet(changed: Boolean, value: Option[VarValue])
    case EvalFailed(id: CellId, message: String, diagnostics: Vector[Diagnostic], stdout: String)
    /** table-shaped values fill `rows` (headers come from the original
      * display); other collections fill `items`
      */
    case Sliced(rows: Vector[Vector[String]], items: Vector[DisplayValue], total: Int)
    case SliceError(message: String)
    case Crashed(message: String)

  private inline def config = CodecMakerConfig.withAllowRecursiveTypes(true)
  given requestCodec: JsonValueCodec[KernelRequest] = JsonCodecMaker.make(config)
  given responseCodec: JsonValueCodec[KernelResponse] = JsonCodecMaker.make(config)
