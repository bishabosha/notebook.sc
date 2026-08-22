package notebook.kernel

import java.nio.file.Path

import scala.collection.mutable
import scala.quoted.{Quotes, quotes}
import scala.tasty.inspector.{Inspector, Tasty, TastyInspector}
import scala.util.control.NonFatal

/** Inspects the TASTy output produced by compiling a cell's wrapper object —
  * the source of truth for what the cell defines, unaffected by erasure.
  *
  * Two things come out of it: the declared Scala type of every `val` (for the
  * inspector UI), and the full list of importable member names — vals, defs,
  * classes, objects, enums, type aliases and givens (anonymous givens too,
  * via their mangled names) — which is what makes definitions visible to
  * other cells.
  */
object TastyBindings:

  final case class Member(name: String, kind: String)
  final case class Members(
      valTypes: Map[String, notebook.core.TypeInfo],
      exports: Vector[Member],
      /** writes to vars owned by OTHER cell objects, as
        * (ownerObjectName, varName) — the DAG cannot see these
        */
      foreignVarWrites: Vector[(String, String)] = Vector.empty,
      /** references into OTHER cell objects, as (ownerObjectName, memberName)
        * — the post-typer facts the DAG edges are built from. Only the
        * in-compile extraction phase fills this; the TASTy fallback leaves it
        * empty and callers fall back to parse-level resolution.
        */
      usedMembers: Vector[(String, String)] = Vector.empty,
      /** the cell's top-level `import` clauses as source text, re-typed into
        * downstream compiles so imports propagate to cells below (in-compile
        * extraction only, like [[usedMembers]])
        */
      importClauses: Vector[String] = Vector.empty
  )

  object Members:
    val empty: Members = Members(Map.empty, Vector.empty)

  def readMembers(tastyFile: Path, classpath: Seq[String], objectName: String): Members =
    val moduleClassName = objectName + "$"
    val valTypes = mutable.Map.empty[String, notebook.core.TypeInfo]
    val exports = mutable.LinkedHashMap.empty[String, Member]
    val foreignWrites = mutable.LinkedHashSet.empty[(String, String)]

    def addForeignWrite(ownerName: String, varName: String): Unit =
      val owner = ownerName.stripSuffix("$")
      if owner.startsWith("Cell_") && owner != objectName then
        foreignWrites += ((owner, varName))

    // names starting with "__" are kernel instrumentation (__result, __display_*)
    def add(name: String, kind: String): Unit =
      if !name.startsWith("__") && !exports.contains(name) then exports(name) = Member(name, kind)

    val inspector = new Inspector:
      def inspect(using Quotes)(tastys: List[Tasty[quotes.type]]): Unit =
        import quotes.reflect.*

        // dotc's RefinedPrinter sugars named tuples etc.; the quotes-level
        // code printers do not. Fall back to the public printer if internals shift.
        def showType(tpe: TypeRepr): String =
          try
            val impl = quotes.asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
            // color:never — the printer would otherwise emit ANSI escapes
            val plainCtx = impl.ctx.fresh.setSetting(impl.ctx.settings.color, "never")
            tpe.asInstanceOf[dotty.tools.dotc.core.Types.Type].show(using plainCtx)
          catch case NonFatal(_) => tpe.show(using Printer.TypeReprShortCode)


        // structural type tree for rich display (fold + highlight in the UI);
        // anything unhandled degrades to Other(prettyPrinted)
        def toNode(t: TypeRepr, depth: Int): notebook.core.TypeNode =
          import notebook.core.TypeNode as N
          def fallback = N.Other(clean(showType(t)))
          if depth > 10 then fallback
          else
            try
              t match
                case Refinement(_, _, _) =>
                  var base: TypeRepr = t
                  var members = List.empty[(String, String, N)]
                  var guard = 0
                  while guard < 64 && (base match { case Refinement(_, _, _) => true; case _ => false }) do
                    guard += 1
                    base match
                      case Refinement(parent, name, info) =>
                        val (kind, node) = info match
                          case TypeBounds(lo, hi) if lo =:= hi => ("type", toNode(hi, depth + 1))
                          case tb: TypeBounds                  => ("type", N.Other(clean(showType(tb))))
                          case _: MethodType | _: PolyType | _: ByNameType =>
                            ("def", N.Other(clean(showType(info))))
                          case other => ("val", toNode(other, depth + 1))
                        members = (kind, name, node) :: members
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
                  val symName = sym.name
                  def genericApplied =
                    N.Applied(toNode(tycon, depth + 1), args.map(toNode(_, depth + 1)).toVector)
                  if symName == "NamedTuple" && args.length == 2 then
                    (constStrings(args(0)), tupleTypes(args(1))) match
                      case (Some(ls), Some(vs)) if ls.length == vs.length =>
                        N.NamedTupleOf(ls, vs.map(toNode(_, depth + 1)).toVector)
                      case _ => genericApplied
                  else if sym.fullName.matches("""scala\.Function\d+""") && args.nonEmpty then
                    N.FunctionOf(args.init.map(toNode(_, depth + 1)).toVector, toNode(args.last, depth + 1))
                  else if sym.fullName.matches("""scala\.Tuple\d+""") then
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

        def tupleTypes(t: TypeRepr): Option[List[TypeRepr]] = t match
          case AppliedType(tc, as) if tc.typeSymbol.fullName.matches("""scala\.Tuple\d+""") => Some(as)
          case AppliedType(tc, List(h, tl)) if tc.typeSymbol.name == "*:" => tupleTypes(tl).map(h :: _)
          case tr: TermRef if tr.termSymbol.name == "EmptyTuple" => Some(Nil)
          case _ if t.typeSymbol.name.stripSuffix("$") == "EmptyTuple" => Some(Nil)
          case _ => None

        def constStrings(t: TypeRepr): Option[Vector[String]] =
          tupleTypes(t).flatMap { ts =>
            val ss = ts.collect { case ConstantType(StringConstant(s)) => s }
            if ss.length == ts.length then Some(ss.toVector) else None
          }

        def owned(sym: Symbol): Boolean =
          val owner = sym.maybeOwner
          !owner.isNoSymbol && (owner.name == moduleClassName || owner.name == objectName)

        def exported(sym: Symbol): Boolean =
          val flags = sym.flags
          !flags.is(Flags.Private) && !flags.is(Flags.Protected) && !flags.is(Flags.Artifact)

        object traverser extends TreeTraverser:
          override def traverseTree(tree: Tree)(owner: Symbol): Unit =
            tree match
              case vd: ValDef if owned(vd.symbol) =>
                val flags = vd.symbol.flags
                if exported(vd.symbol) then
                  if flags.is(Flags.Module) then
                    if !flags.is(Flags.Synthetic) then add(vd.name, "object")
                  else if flags.is(Flags.Given) then add(vd.name, "given")
                  else if !vd.name.startsWith("__display_") then
                    val printed = clean(showType(vd.tpt.tpe))
                    valTypes(vd.name) = notebook.core.TypeInfo
                      .of(printed)
                      .copy(tree = notebook.core.TypeTree.fromNode(toNode(vd.tpt.tpe, 0)))
                    add(vd.name, "val")
                super.traverseTree(tree)(owner)
              case dd: DefDef if owned(dd.symbol) =>
                val flags = dd.symbol.flags
                if exported(dd.symbol) && !flags.is(Flags.Synthetic)
                  && dd.name != "<init>" && !dd.name.contains("$")
                then add(dd.name, if flags.is(Flags.Given) then "given" else "def")
                super.traverseTree(tree)(owner)
              case cd: ClassDef if owned(cd.symbol) =>
                // module classes (`Foo$`) are covered by their module val
                if exported(cd.symbol) && !cd.name.endsWith("$") && !cd.symbol.flags.is(Flags.Synthetic)
                then add(cd.name, "class")
                super.traverseTree(tree)(owner)
              case td: TypeDef if owned(td.symbol) =>
                if exported(td.symbol) && !td.symbol.flags.is(Flags.Synthetic) then add(td.name, "type")
                super.traverseTree(tree)(owner)
              case Assign(lhs, _) =>
                // `x = 5` on a var imported from another cell generation
                val sym = lhs.symbol
                if !sym.isNoSymbol && !sym.maybeOwner.isNoSymbol then
                  addForeignWrite(sym.maybeOwner.name, sym.name)
                super.traverseTree(tree)(owner)
              case Apply(sel @ Select(_, nm), _) if nm.endsWith("_=") =>
                // the same write after dotc rewrites it to the setter
                val sym = sel.symbol
                if !sym.isNoSymbol && !sym.maybeOwner.isNoSymbol then
                  addForeignWrite(sym.maybeOwner.name, nm.stripSuffix("_="))
                super.traverseTree(tree)(owner)
              case _ =>
                super.traverseTree(tree)(owner)
        tastys.foreach(t => traverser.traverseTree(t.ast)(t.ast.symbol))

    try
      TastyInspector.inspectAllTastyFiles(List(tastyFile.toString), Nil, classpath.toList)(inspector)
      Members(valTypes.toMap, exports.values.toVector, foreignWrites.toVector)
    catch
      case NonFatal(e) =>
        System.err.println(s"[kernel] tasty inspection failed for $tastyFile: $e")
        Members.empty

  /** Strip cell-wrapper prefixes (`Cell_c2_3.Point` -> `Point`) and tidy
    * dotc's spaced colons in named-tuple/refinement types.
    */
  def clean(tpe: String): String =
    tpe.replaceAll("""Cell_\w+\.""", "").replace(" : ", ": ")
