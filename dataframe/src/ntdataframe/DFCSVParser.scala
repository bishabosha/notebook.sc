package ntdataframe

import java.time.LocalDate

import NamedTuple.AnyNamedTuple
import NamedTuple.DropNames
import NamedTuple.NamedTuple

trait ParsersOf[T <: AnyNamedTuple]:
  def parsers: IArray[DFCSVParser[?]]

object ParsersOf:
  final class ParsersOfNT[T <: AnyNamedTuple](ps: Tuple) extends ParsersOf[T]:
    val parsers = ps.toIArray.map(_.asInstanceOf[DFCSVParser[?]])

  transparent inline given [T <: AnyNamedTuple]: ParsersOf[T] =
    new ParsersOfNT[T](compiletime.summonAll[Tuple.Map[DropNames[T], DFCSVParser]])

trait DFCSVParser[T]:
  def parse(cell: String): T

object DFCSVParser:
  // named so custom parsers can wrap them, e.g.
  // `given DFCSVParser[BigDecimal] = DFCSVParser.bigDecimal.orBlank(BigDecimal(0))`
  given int: DFCSVParser[Int] with
    def parse(cell: String): Int = cell.toInt
  given long: DFCSVParser[Long] with
    def parse(cell: String): Long = cell.toLong
  given double: DFCSVParser[Double] with
    def parse(cell: String): Double = cell.toDouble
  given string: DFCSVParser[String] with
    def parse(cell: String): String = cell
  given boolean: DFCSVParser[Boolean] with
    def parse(cell: String): Boolean = cell.toBoolean
  given localDate: DFCSVParser[LocalDate] with
    def parse(cell: String): LocalDate = LocalDate.parse(cell)
  given yearMonth: DFCSVParser[java.time.YearMonth] with
    def parse(cell: String): java.time.YearMonth = java.time.YearMonth.parse(cell)
  given bigDecimal: DFCSVParser[BigDecimal] with
    def parse(cell: String): BigDecimal = BigDecimal(cell)

  /** Blank cells parse as None, anything else through the element parser —
    * the honest type for columns with missing values.
    */
  given option[A](using p: DFCSVParser[A]): DFCSVParser[Option[A]] with
    def parse(cell: String): Option[A] =
      if cell.trim.isEmpty then None else Some(p.parse(cell))

  extension [A](p: DFCSVParser[A])
    /** Parse blank cells as `default` instead of failing — the domain choice
      * when blank means "nothing here" (e.g. no movement on a statement).
      */
    def orBlank(default: A): DFCSVParser[A] =
      cell => if cell.trim.isEmpty then default else p.parse(cell)

/** Cell encoders for [[DataFrame.writeCSV]] — duals of [[DFCSVParser]], so a
  * written frame reads back with the standard parsers (round-trip).
  */
trait DFCSVWriter[T]:
  def write(v: T): String

object DFCSVWriter:
  given int: DFCSVWriter[Int] = _.toString
  given long: DFCSVWriter[Long] = _.toString
  given double: DFCSVWriter[Double] = _.toString
  given string: DFCSVWriter[String] = identity(_)
  given boolean: DFCSVWriter[Boolean] = _.toString
  given localDate: DFCSVWriter[LocalDate] = _.toString // ISO, what the parser reads
  given yearMonth: DFCSVWriter[java.time.YearMonth] = _.toString
  given bigDecimal: DFCSVWriter[BigDecimal] = _.toString

  /** None writes as a blank cell — the dual of the blank-as-None parser. */
  given option[A](using w: DFCSVWriter[A]): DFCSVWriter[Option[A]] with
    def write(v: Option[A]): String = v.fold("")(w.write)

trait WritersOf[T <: AnyNamedTuple]:
  def writers: IArray[DFCSVWriter[?]]

object WritersOf:
  final class WritersOfNT[T <: AnyNamedTuple](ws: Tuple) extends WritersOf[T]:
    val writers = ws.toIArray.map(_.asInstanceOf[DFCSVWriter[?]])

  transparent inline given [T <: AnyNamedTuple]: WritersOf[T] =
    new WritersOfNT[T](compiletime.summonAll[Tuple.Map[DropNames[T], DFCSVWriter]])
