package ntdataframe

import NamedTuple.AnyNamedTuple
import NamedTuple.Names
import NamedTuple.DropNames
import NamedTuple.NamedTuple

object TupleUtils:
  trait NamesOf[T]:
    def names: IArray[String]

  object NamesOf:
    final class NamesOfNT[T](ns: Tuple) extends NamesOf[T]:
      val names = ns.toIArray.map(_.asInstanceOf[String])

    transparent inline given [T]: NamesOf[T] =
      new NamesOfNT[T](compiletime.constValueTuple[Names[NamedTuple.From[T]]])

  type ContainsAll[X <: Tuple, Y <: Tuple] <: Boolean = X match
    case x *: xs =>
      Tuple.Contains[Y, x] match
        case true  => ContainsAll[xs, Y]
        case false => false
    case EmptyTuple => true

  type SubNames[T] = [N <: Tuple] =>> ContainsAll[
    N,
    Names[NamedTuple.From[T]]
  ] =:= true

  type SubName[T] = [Name <: String] =>> Tuple.Contains[
    Names[NamedTuple.From[T]],
    Name
  ] =:= true

  type InverseMapNT[T <: AnyNamedTuple, F[_]] =
    NamedTuple.Map[T, [X] =>> X match { case F[t] => t }]

  type FilterNames[N <: Tuple, T] <: AnyNamedTuple = NamedTuple.From[T] match
    case NamedTuple[ns, vs] => FilterNames0[N, ns, vs, EmptyTuple, EmptyTuple]

  type FilterName[N <: String, T] = FilterNames[N *: EmptyTuple, T]

  type Project[T <: AnyNamedTuple, F[_, _]] =
    NamedTuple[
      Names[T],
      Tuple.Map[Tuple.Zip[Names[T], DropNames[T]], [X] =>> X match { case (n, t) => F[n, t] }]
    ]

  type FilterNames0[
      Ns <: Tuple,
      Ns1 <: Tuple,
      Vs1 <: Tuple,
      AccN <: Tuple,
      AccV <: Tuple
  ] <: AnyNamedTuple =
    Ns match
      case n *: ns =>
        FilterName0[n, Ns1, Vs1] match
          case Some[v] => FilterNames0[ns, Ns1, Vs1, n *: AccN, v *: AccV]
      case EmptyTuple => NamedTuple[Tuple.Reverse[AccN], Tuple.Reverse[AccV]]

  type FilterName0[N, Ns1 <: Tuple, Vs1 <: Tuple] <: Option[Any] =
    (Ns1, Vs1) match
      case (N *: ns, v *: vs) => Some[v]
      case (_ *: ns, _ *: vs) => FilterName0[N, ns, vs]

  type ReplaceName[Ns <: Tuple, N1, N2] <: Tuple = Ns match
    case N1 *: rest => N2 *: rest
    case h *: rest  => h *: ReplaceName[rest, N1, N2]

  /** Schema of `T` with column `N1` renamed to `N2` (values unchanged). */
  type RenameCol[T, N1 <: String, N2 <: String] =
    NamedTuple[
      ReplaceName[Names[NamedTuple.From[T]], N1, N2],
      DropNames[NamedTuple.From[T]]
    ]

  type DropName[Ns <: Tuple, N] <: Tuple = Ns match
    case N *: rest => rest
    case h *: rest => h *: DropName[rest, N]

  /** The non-key columns `U` contributes to a join on key `K`, in `U`'s order. */
  type JoinCols[U, K <: String] =
    FilterNames[DropName[Names[NamedTuple.From[U]], K], U]

  /** Result schema of joining `T` with `U` on shared key column `K`. */
  type JoinResult[T, U, K <: String] =
    NamedTuple.Concat[NamedTuple.From[T], JoinCols[U, K]]

  /** [[JoinCols]] with every contributed column wrapped in `Option` — the
    * schema a defaulting-free left join produces.
    */
  type OptJoinResult[T, U, K <: String] =
    NamedTuple.Concat[NamedTuple.From[T], NamedTuple.Map[JoinCols[U, K], Option]]

  type OptJoinResult2[T, U, K1 <: String, K2 <: String] =
    NamedTuple.Concat[NamedTuple.From[T], NamedTuple.Map[JoinCols2[U, K1, K2], Option]]

  type OptJoinResult3[T, U, K1 <: String, K2 <: String, K3 <: String] =
    NamedTuple.Concat[NamedTuple.From[T], NamedTuple.Map[JoinCols3[U, K1, K2, K3], Option]]

  /** The non-key columns `U` contributes to a join on keys `K1, K2`. */
  type JoinCols2[U, K1 <: String, K2 <: String] =
    FilterNames[DropName[DropName[Names[NamedTuple.From[U]], K1], K2], U]

  /** Result schema of joining `T` with `U` on shared key columns `K1, K2`. */
  type JoinResult2[T, U, K1 <: String, K2 <: String] =
    NamedTuple.Concat[NamedTuple.From[T], JoinCols2[U, K1, K2]]

  /** The non-key columns `U` contributes to a join on keys `K1, K2, K3`. */
  type JoinCols3[U, K1 <: String, K2 <: String, K3 <: String] =
    FilterNames[DropName[DropName[DropName[Names[NamedTuple.From[U]], K1], K2], K3], U]

  /** Result schema of joining `T` with `U` on shared key columns `K1, K2, K3`. */
  type JoinResult3[T, U, K1 <: String, K2 <: String, K3 <: String] =
    NamedTuple.Concat[NamedTuple.From[T], JoinCols3[U, K1, K2, K3]]
