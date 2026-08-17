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
  final case class Members(valTypes: Map[String, String], exports: Vector[Member])

  object Members:
    val empty: Members = Members(Map.empty, Vector.empty)

  def readMembers(tastyFile: Path, classpath: Seq[String], objectName: String): Members =
    val moduleClassName = objectName + "$"
    val valTypes = mutable.Map.empty[String, String]
    val exports = mutable.LinkedHashMap.empty[String, Member]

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
            tpe.asInstanceOf[dotty.tools.dotc.core.Types.Type].show(using impl.ctx)
          catch case NonFatal(_) => tpe.show(using Printer.TypeReprShortCode)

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
                    valTypes(vd.name) = clean(showType(vd.tpt.tpe))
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
              case _ =>
                super.traverseTree(tree)(owner)
        tastys.foreach(t => traverser.traverseTree(t.ast)(t.ast.symbol))

    try
      TastyInspector.inspectAllTastyFiles(List(tastyFile.toString), Nil, classpath.toList)(inspector)
      Members(valTypes.toMap, exports.values.toVector)
    catch
      case NonFatal(e) =>
        System.err.println(s"[kernel] tasty inspection failed for $tastyFile: $e")
        Members.empty

  /** Strip cell-wrapper prefixes (`Cell_c2_3.Point` -> `Point`) and tidy
    * dotc's spaced colons in named-tuple/refinement types.
    */
  def clean(tpe: String): String =
    tpe.replaceAll("""Cell_\w+\.""", "").replace(" : ", ": ")
