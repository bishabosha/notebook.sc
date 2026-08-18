package notebook.core

/** Structural syntax tree of a binding's type, for rich display: the UI can
  * syntax-highlight tokens and fold large parts (refinement bodies). Anything
  * not covered structurally degrades to [[TypeNode.Other]] with the compiler's
  * pretty-printed text.
  *
  * Only self-recursive through the enum itself (parallel vectors instead of
  * nested member records) — recursion through a separate case class trips
  * jsoniter codegen on Scala 3.8.
  */
enum TypeNode:
  /** A plain (possibly qualified) type or term reference: `Foo`, `Mirror.Product`. */
  case Ref(name: String)
  /** A literal type: `"Foo"`, `42`. */
  case Constant(value: String)
  /** `tycon[args...]` */
  case Applied(tycon: TypeNode, args: Vector[TypeNode])
  /** `(a, b, c)` */
  case TupleOf(elems: Vector[TypeNode])
  /** `(x: Int, y: Int)` — names and values are parallel. */
  case NamedTupleOf(names: Vector[String], values: Vector[TypeNode])
  /** `(a, b) => r` */
  case FunctionOf(params: Vector[TypeNode], result: TypeNode)
  /** `a & b` / `a | b` — a vector because two bare self-reference fields in
    * one case also trip jsoniter codegen on Scala 3.8
    */
  case Infix(op: String, operands: Vector[TypeNode])
  /** `base { kind name = value; ... }` — kinds/names/values are parallel
    * ("type" | "val" | "def"). The UI folds the body.
    */
  case Refined(
      base: TypeNode,
      memberKinds: Vector[String],
      memberNames: Vector[String],
      memberValues: Vector[TypeNode]
  )
  /** Fallback: pretty-printed text of anything unhandled. */
  case Other(text: String)

object TypeNode:
  val emptyTree: TypeNode = Other("")


/** Wire form of [[TypeNode]]: a flat arena of non-recursive nodes with child
  * indices. jsoniter's Scala 3.8 codegen mis-orders generated defs for larger
  * recursive enums (see the Infix note above — it's a threshold, not one
  * case), so the serialized representation avoids recursion entirely.
  * Children are always appended after their parent, so indices increase and
  * decoding terminates.
  */
final case class TypeTree(nodes: Vector[TypeTree.Node]):
  def root: TypeNode = decode(0)

  private def decode(i: Int): TypeNode =
    import TypeNode.*
    if i < 0 || i >= nodes.length then Other("")
    else
      val n = nodes(i)
      def kids: Vector[TypeNode] = n.children.filter(_ > i).map(decode)
      n.kind match
        case "ref"     => Ref(n.text)
        case "const"   => Constant(n.text)
        case "applied" => if kids.isEmpty then Other(n.text) else Applied(kids.head, kids.tail)
        case "tuple"   => TupleOf(kids)
        case "named"   => NamedTupleOf(n.names, kids)
        case "fun"     => if kids.isEmpty then Other(n.text) else FunctionOf(kids.init, kids.last)
        case "infix"   => Infix(n.text, kids)
        case "refined" => if kids.isEmpty then Other(n.text) else Refined(kids.head, n.kinds, n.names, kids.tail)
        case _         => Other(n.text)

object TypeTree:
  val empty: TypeTree = TypeTree(Vector.empty)

  final case class Node(
      kind: String,
      text: String = "",
      names: Vector[String] = Vector.empty,
      kinds: Vector[String] = Vector.empty,
      children: Vector[Int] = Vector.empty
  )

  def fromNode(rootNode: TypeNode): TypeTree =
    import TypeNode.*
    val buf = scala.collection.mutable.ArrayBuffer.empty[Node]
    def add(n: TypeNode): Int =
      val idx = buf.length
      buf += Node("other") // reserve the slot so children get later indices
      val encoded = n match
        case Ref(name)      => Node("ref", name)
        case Constant(v)    => Node("const", v)
        case Applied(t, as) => Node("applied", children = (t +: as).map(add))
        case TupleOf(es)    => Node("tuple", children = es.map(add))
        case NamedTupleOf(names, vs) => Node("named", names = names, children = vs.map(add))
        case FunctionOf(ps, r)       => Node("fun", children = (ps :+ r).map(add))
        case Infix(op, os)           => Node("infix", op, children = os.map(add))
        case Refined(base, ks, ns, vs) =>
          Node("refined", names = ns, kinds = ks, children = (base +: vs).map(add))
        case Other(text) => Node("other", text)
      buf(idx) = encoded
      idx
    add(rootNode)
    TypeTree(buf.toVector)
