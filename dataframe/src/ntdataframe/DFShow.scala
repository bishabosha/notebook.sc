package ntdataframe

import java.time.LocalDate

trait DFShow[T]:
  extension (t: T) def show: String

object DFShow:
  given DFShow[Int] with
    extension (t: Int) def show: String = t.toString
  given DFShow[Long] with
    extension (t: Long) def show: String = t.toString
  given DFShow[Double] with
    extension (t: Double) def show: String = t.toString
  given DFShow[String] with
    extension (t: String) def show: String = t
  given DFShow[Boolean] with
    extension (t: Boolean) def show: String = t.toString
  given DFShow[LocalDate] with
    extension (t: LocalDate) def show: String = t.toString
  given DFShow[java.time.YearMonth] with
    extension (t: java.time.YearMonth) def show: String = t.toString
  given DFShow[BigDecimal] with
    extension (t: BigDecimal) def show: String = t.toString
  /** None shows as a blank cell, mirroring how it arrives in CSVs. (Named:
    * [[DataFrame.leftJoin]] instantiates it for the wrapped right columns.)
    */
  given optionShow: [A] => (s: DFShow[A]) => DFShow[Option[A]]:
    extension (t: Option[A]) def show: String = t.fold("")(_.show)
