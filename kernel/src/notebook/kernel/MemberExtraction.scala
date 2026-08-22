package notebook.kernel

import scala.collection.mutable
import scala.util.control.NonFatal

import dotty.tools.dotc.ast.tpd
import dotty.tools.dotc.core.Constants
import dotty.tools.dotc.core.Contexts.{ctx, Context}
import dotty.tools.dotc.core.Flags
import dotty.tools.dotc.core.NameOps.*
import dotty.tools.dotc.core.Phases.Phase
import dotty.tools.dotc.core.Symbols.{defn, Symbol}
import dotty.tools.dotc.core.Types.*

/** Extracts a cell's members (declared val types, importable exports, foreign
  * var writes) during the resident compile itself: a phase appended to the
  * frontend, walking the same typed trees the pickler writes. This replaces
  * the per-eval `TastyInspector` round trip — a fresh compiler context whose
  * classpath scan dominated kernel bookkeeping (~50ms of the ~90ms per-eval
  * overhead). [[TastyBindings.readMembers]] remains as the fallback when the
  * phase fails and for TASTy files this process did not just compile.
  *
  * The traverser mirrors [[TastyBindings]]' quotes-level one; both must agree
  * on what a cell exports.
  */
/** The cross-run half of member extraction: dotc instantiates a fresh phase
  * instance per compile plan, so the state armed before a compile and read
  * after it lives here, shared by every [[MemberExtractionPhase]] the plan
  * creates.
  */
final class MemberCollector:
  // the wrapper object of the compile in flight; None disables the phase
  private[kernel] var targetObject: Option[String] = None
  private[kernel] var collected: TastyBindings.Members = TastyBindings.Members.empty
  private[kernel] var failed = false

  /** Arm extraction for the next compile (kernel evals are single-threaded). */
  def prepare(objectName: Option[String]): Unit =
    targetObject = objectName
    collected = TastyBindings.Members.empty
    failed = false

  /** The members collected by the last compile; None when extraction was
    * disabled or failed (callers then fall back to TASTy inspection).
    */
  def take(): Option[TastyBindings.Members] =
    val result = if targetObject.isEmpty || failed then None else Some(collected)
    targetObject = None
    result

final class MemberExtractionPhase(collector: MemberCollector) extends Phase:

  override def phaseName: String = "notebookMembers"

  override def run(using Context): Unit =
    collector.targetObject.foreach { objectName =>
      try collector.collected = extract(ctx.compilationUnit.tpdTree, objectName)
      catch
        case NonFatal(e) =>
          collector.failed = true
          System.err.println(s"[kernel] member extraction failed for $objectName: $e")
    }

  private def extract(root: tpd.Tree, objectName: String)(using Context): TastyBindings.Members =
    val moduleClassName = objectName + "$"
    val valTypes = mutable.Map.empty[String, notebook.core.TypeInfo]
    val exports = mutable.LinkedHashMap.empty[String, TastyBindings.Member]
    val foreignWrites = mutable.LinkedHashSet.empty[(String, String)]
    val usedMembers = mutable.LinkedHashSet.empty[(String, String)]

    def addForeignWrite(ownerName: String, varName: String): Unit =
      val owner = ownerName.stripSuffix("$")
      if owner.startsWith("Cell_") && owner != objectName then
        foreignWrites += ((owner, varName))

    // a reference into ANOTHER cell's wrapper object: the exact post-typer
    // fact the DAG is built from (parse-level Ident scanning fabricated
    // edges for locally-shadowed names and missed implicit-resolution uses)
    def recordUse(sym: Symbol): Unit =
      if sym.exists && !sym.isRoot then
        val top = sym.topLevelClass
        if top.exists && top.maybeOwner == defn.EmptyPackageClass then
          val owner = top.name.stripModuleClassSuffix.toString
          if owner.startsWith("Cell_") && owner != objectName then
            usedMembers += ((owner, sym.name.stripModuleClassSuffix.toString))

    // type-only references (annotations, inferred types) reach other cells
    // through NamedType parts rather than trees; `seen` guards recursive types
    val typeRefRecorder = new TypeTraverser:
      private val seen = mutable.HashSet.empty[Type]
      def traverse(t: Type): Unit =
        if seen.add(t) then
          t match
            case tr: NamedType =>
              recordUse(tr.symbol)
              traverseChildren(t)
            case _ => traverseChildren(t)

    // names starting with "__" are kernel instrumentation (__result, __display_*)
    def add(name: String, kind: String): Unit =
      if !name.startsWith("__") && !exports.contains(name) then
        exports(name) = TastyBindings.Member(name, kind)

    // the compile runs with -color:never, so `show` is already plain
    def showType(tpe: Type): String = tpe.show

    def clean(s: String): String = TastyBindings.clean(s)

    // structural type tree for rich display (fold + highlight in the UI);
    // anything unhandled degrades to Other(prettyPrinted)
    def toNode(t: Type, depth: Int): notebook.core.TypeNode =
      import notebook.core.TypeNode as N
      def fallback = N.Other(clean(showType(t)))
      if depth > 10 then fallback
      else
        try
          t match
            case RefinedType(_, _, _) =>
              var base: Type = t
              var members = List.empty[(String, String, N)]
              var guard = 0
              while guard < 64 && base.isInstanceOf[RefinedType] do
                guard += 1
                base match
                  case RefinedType(parent, name, info) =>
                    val (kind, node) = info match
                      case TypeAlias(alias) => ("type", toNode(alias, depth + 1))
                      case tb: TypeBounds   => ("type", N.Other(clean(showType(tb))))
                      case _: MethodType | _: PolyType | _: ExprType =>
                        ("def", N.Other(clean(showType(info))))
                      case other => ("val", toNode(other, depth + 1))
                    members = (kind, name.toString, node) :: members
                    base = parent
                  case _ => ()
              N.Refined(
                toNode(base, depth + 1),
                members.map(_._1).toVector,
                members.map(_._2).toVector,
                members.map(_._3).toVector
              )
            case AppliedType(tycon, args) =>
              val sym = tycon.typeSymbol
              val symName = sym.name.toString
              def genericApplied =
                N.Applied(toNode(tycon, depth + 1), args.map(toNode(_, depth + 1)).toVector)
              if symName == "NamedTuple" && args.length == 2 then
                (constStrings(args(0)), tupleTypes(args(1))) match
                  case (Some(ls), Some(vs)) if ls.length == vs.length =>
                    N.NamedTupleOf(ls, vs.map(toNode(_, depth + 1)).toVector)
                  case _ => genericApplied
              else if sym.fullName.toString.matches("""scala\.Function\d+""") && args.nonEmpty then
                N.FunctionOf(
                  args.init.map(toNode(_, depth + 1)).toVector,
                  toNode(args.last, depth + 1)
                )
              else if sym.fullName.toString.matches("""scala\.Tuple\d+""") then
                N.TupleOf(args.map(toNode(_, depth + 1)).toVector)
              else if symName == "*:" then
                tupleTypes(t) match
                  case Some(es) => N.TupleOf(es.map(toNode(_, depth + 1)).toVector)
                  case None     => genericApplied
              else genericApplied
            case ConstantType(c) => N.Constant(c.show)
            case AndType(l, r)   => N.Infix("&", Vector(toNode(l, depth + 1), toNode(r, depth + 1)))
            case OrType(l, r)    => N.Infix("|", Vector(toNode(l, depth + 1), toNode(r, depth + 1)))
            case _: TypeRef | _: TermRef | _: ThisType | _: ParamRef => N.Ref(clean(showType(t)))
            case _ => fallback
        catch case NonFatal(_) => fallback

    def tupleTypes(t: Type): Option[List[Type]] = t match
      case AppliedType(tc, as) if tc.typeSymbol.fullName.toString.matches("""scala\.Tuple\d+""") =>
        Some(as)
      case AppliedType(tc, List(h, tl)) if tc.typeSymbol.name.toString == "*:" =>
        tupleTypes(tl).map(h :: _)
      case tr: TermRef if tr.symbol.name.toString == "EmptyTuple" => Some(Nil)
      case _ if t.typeSymbol.name.toString.stripSuffix("$") == "EmptyTuple" => Some(Nil)
      case _ => None

    def constStrings(t: Type): Option[Vector[String]] =
      tupleTypes(t).flatMap { ts =>
        val ss = ts.collect {
          case ConstantType(c) if c.tag == Constants.StringTag => c.stringValue
        }
        if ss.length == ts.length then Some(ss.toVector) else None
      }

    def owned(sym: Symbol): Boolean =
      val owner = sym.maybeOwner
      owner.exists && {
        val n = owner.name.toString
        n == moduleClassName || n == objectName
      }

    def exported(sym: Symbol): Boolean =
      !sym.is(Flags.Private) && !sym.is(Flags.Protected) && !sym.is(Flags.Artifact)

    val traverser = new tpd.TreeTraverser:
      def traverse(tree: tpd.Tree)(using Context): Unit =
        tree match
          case vd: tpd.ValDef if owned(vd.symbol) =>
            val sym = vd.symbol
            if exported(sym) then
              val name = vd.name.toString
              if sym.is(Flags.Module) then
                if !sym.is(Flags.Synthetic) then add(name, "object")
              else if sym.is(Flags.Given) then add(name, "given")
              else if !name.startsWith("__display_") then
                val printed = clean(showType(vd.tpt.tpe))
                valTypes(name) = notebook.core.TypeInfo
                  .of(printed)
                  .copy(tree = notebook.core.TypeTree.fromNode(toNode(vd.tpt.tpe, 0)))
                add(name, "val")
            traverseChildren(tree)
          case dd: tpd.DefDef if owned(dd.symbol) =>
            val sym = dd.symbol
            val name = dd.name.toString
            if exported(sym) && !sym.is(Flags.Synthetic)
              && name != "<init>" && !name.contains("$")
            then add(name, if sym.is(Flags.Given) then "given" else "def")
            traverseChildren(tree)
          case td: tpd.TypeDef if owned(td.symbol) =>
            val name = td.name.toString
            if td.isClassDef then
              // module classes (`Foo$`) are covered by their module val
              if exported(td.symbol) && !name.endsWith("$") && !td.symbol.is(Flags.Synthetic)
              then add(name, "class")
            else if exported(td.symbol) && !td.symbol.is(Flags.Synthetic) then add(name, "type")
            traverseChildren(tree)
          case tpd.Assign(lhs, _) =>
            // `x = 5` on a var owned by another cell object
            val sym = lhs.symbol
            if sym.exists && sym.maybeOwner.exists then
              addForeignWrite(sym.maybeOwner.name.toString, sym.name.toString)
            traverseChildren(tree)
          case tpd.Apply(sel @ tpd.Select(_, nm), _) if nm.toString.endsWith("_=") =>
            // the same write after dotc rewrites it to the setter
            val sym = sel.symbol
            if sym.exists && sym.maybeOwner.exists then
              addForeignWrite(sym.maybeOwner.name.toString, nm.toString.stripSuffix("_="))
            traverseChildren(tree)
          case ref: tpd.RefTree =>
            recordUse(ref.symbol)
            traverseChildren(tree)
          case tt: tpd.TypeTree =>
            if tt.tpe.exists then typeRefRecorder.traverse(tt.tpe)
          case _ =>
            traverseChildren(tree)

    // top-level user imports, harvested as SOURCE TEXT: they are re-typed at
    // injection time into each downstream compile's root context, which
    // keeps them valid across compiler-state discards (typed trees would pin
    // symbols to this base). Only direct children of the wrapper template —
    // imports nested in defs/blocks stay local, as in a plain object.
    val importClauses = mutable.LinkedHashSet.empty[String]
    def collectTopLevelImports(tree: tpd.Tree): Unit = tree match
      case tpd.PackageDef(_, stats) => stats.foreach(collectTopLevelImports)
      case td: tpd.TypeDef if td.name.toString == moduleClassName =>
        td.rhs match
          case tmpl: tpd.Template =>
            tmpl.body.foreach {
              case imp: tpd.Import if imp.span.exists =>
                val content = ctx.compilationUnit.source.content()
                val raw = String(content.slice(imp.span.start, imp.span.end)).trim
                // multi-clause statements give later clauses keyword-less spans
                importClauses += (if raw.startsWith("import") then raw else "import " + raw)
              case _ => ()
            }
          case _ => ()
      case _ => ()
    collectTopLevelImports(root)

    traverser.traverse(root)
    TastyBindings.Members(
      valTypes.toMap,
      exports.values.toVector,
      foreignWrites.toVector,
      usedMembers.toVector,
      importClauses.toVector
    )
  end extract
end MemberExtractionPhase
