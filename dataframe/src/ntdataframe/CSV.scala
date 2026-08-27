package ntdataframe

/** Options for parsing real-world CSV exports — separators, quote
  * conventions, and the "funny shapes" bank statements come in: metadata
  * rows above the column header, summary/total rows below the data.
  */
final case class CSVFormat(
    separator: Char = ',',
    quote: Char = '"',
    /** Bank-export convention (e.g. Credit Suisse): a bare quote inside a
      * quoted cell is literal — the cell only closes on quote+separator or
      * quote+end-of-line. When false, standard `""` escaping applies.
      */
    allowNestedQuotes: Boolean = false,
    /** Trailing rows to drop from the data section (running totals etc.);
      * they are preserved in [[CSVDocument.footer]].
      */
    footerRows: Int = 0,
    /** Drops a parsed data row before decoding (provisional bookings etc.). */
    dropRow: IArray[String] => Boolean = CSVFormat.KeepAll
)

object CSVFormat:
  private[ntdataframe] val KeepAll: IArray[String] => Boolean = _ => false
  val default: CSVFormat = CSVFormat()

/** A structurally parsed CSV file: metadata rows above the located column
  * header (`prelude`), the data `rows` (blank and dropped rows removed), and
  * the trailing `footer` rows — bank exports put balances and totals in the
  * prelude/footer and callers often need them alongside the typed data.
  */
final case class CSVDocument(
    prelude: Vector[IArray[String]],
    header: IArray[String],
    rows: Vector[IArray[String]],
    footer: Vector[IArray[String]]
)

object CSV:

  /** Parse one line into cells. BOM characters are stripped. */
  def parseLine(line0: String, fmt: CSVFormat = CSVFormat.default): IArray[String] =
    val line =
      if line0.indexOf('\uFEFF') >= 0 then line0.replace("\uFEFF", "") else line0
    val cells = IArray.newBuilder[String]
    val cur = StringBuilder()
    var insideQuotes = false
    var i = 0
    val len = line.length
    while i < len do
      val c = line(i)
      if c == fmt.quote then
        if insideQuotes then
          val next = if i + 1 < len then line(i + 1) else fmt.separator
          if fmt.allowNestedQuotes && next != fmt.separator then
            cur += fmt.quote // literal bare quote; only quote+separator/EOL closes
            i += 1
          else if !fmt.allowNestedQuotes && next == fmt.quote then
            cur += fmt.quote // standard "" escape
            i += 2
          else
            insideQuotes = false
            i += 1
        else
          insideQuotes = true
          i += 1
      else if c == fmt.separator && !insideQuotes then
        cells += cur.result()
        cur.clear()
        i += 1
      else
        cur += c
        i += 1
    end while
    cells += cur.result()
    cells.result()
  end parseLine

  /** Parse every line into cells; no header interpretation. */
  def parseAll(src: IterableOnce[String], fmt: CSVFormat = CSVFormat.default): Vector[IArray[String]] =
    src.iterator.map(parseLine(_, fmt)).toVector

  /** Encode one cell: quoted (with `""` escaping) only when it contains the
    * separator, a quote, or a line break — the dual of [[parseLine]] under
    * the standard (non-nested-quote) format.
    */
  def encodeCell(cell: String, fmt: CSVFormat = CSVFormat.default): String =
    if cell.exists(c => c == fmt.separator || c == fmt.quote || c == '\n' || c == '\r') then
      val q = fmt.quote.toString
      q + cell.replace(q, q + q) + q
    else cell

  /** Encode one row of cells as a line. */
  def encodeLine(cells: IterableOnce[String], fmt: CSVFormat = CSVFormat.default): String =
    cells.iterator.map(encodeCell(_, fmt)).mkString(fmt.separator.toString)

  /** Structurally parse a CSV file, locating the column header as the first
    * row that contains every name in `requiredColumns` (cells trimmed for the
    * match). Everything above is [[CSVDocument.prelude]]; the last
    * `fmt.footerRows` rows land in [[CSVDocument.footer]]; blank rows and
    * rows matching `fmt.dropRow` are removed from the data.
    */
  def document(
      src: IterableOnce[String],
      requiredColumns: Seq[String],
      fmt: CSVFormat = CSVFormat.default
  ): CSVDocument =
    val all = parseAll(src, fmt)
    val required = requiredColumns.filter(_.nonEmpty)
    val headerIdx = all.indexWhere(row => required.forall(name => row.exists(_.trim == name)))
    require(
      headerIdx >= 0,
      s"no row contains all expected columns: ${required.mkString(", ")}"
    )
    documentAt(all, headerIdx, fmt)

  private[ntdataframe] def documentAt(
      all: Vector[IArray[String]],
      headerIdx: Int,
      fmt: CSVFormat
  ): CSVDocument =
    val after = all.drop(headerIdx + 1)
    val footer = after.takeRight(fmt.footerRows)
    val body = after.dropRight(fmt.footerRows)
    val rows = body.filterNot(r => isBlank(r) || fmt.dropRow(r))
    CSVDocument(all.take(headerIdx), all(headerIdx), rows, footer)

  private def isBlank(row: IArray[String]): Boolean = row.forall(_.trim.isEmpty)

  /** Explore an unknown CSV: detect the separator, locate the header row of
    * the largest rectangular block (metadata preludes fall out naturally),
    * and guess a type per column — enough to decide a schema. See
    * [[CSVSniff.schema]] for a pasteable starting point.
    */
  def sniff(src: IterableOnce[String]): CSVSniff =
    CSVSniff.sniff(src.iterator.toVector)

  /** Explore with a known format (e.g. nested quotes) but unknown schema. */
  def sniff(src: IterableOnce[String], fmt: CSVFormat): CSVSniff =
    CSVSniff.sniff(src.iterator.toVector, fmt)
end CSV

/** One column of a sniffed CSV: inferred cell type, blank-cell count, and a
  * few sample values — the facts needed to decide a schema field.
  */
final case class ColumnGuess(
    name: String,
    tpe: String,
    blank: Int,
    samples: Vector[String]
)

/** Result of exploring an unknown CSV (see [[CSV.sniff]]): the detected
  * format, the structurally parsed document, and per-column type guesses.
  */
final case class CSVSniff(
    format: CSVFormat,
    document: CSVDocument,
    columns: Vector[ColumnGuess]
):

  /** All-string frame of the data rows, for browsing. */
  def frame: DataFrame[Any] = DataFrame.readAnyCSV(document)

  /** A pasteable named-tuple schema from the inferred types. Columns with
    * blank cells become Option[T] (blank parses as None; use
    * `DFCSVParser.<base>.orBlank(default)` instead when blank has a domain
    * meaning); unnamed columns are skipped (typed reads select by name).
    */
  def schema: String =
    def plainLabel(n: String) =
      n.nonEmpty && n.head.isUnicodeIdentifierStart && n.forall(_.isUnicodeIdentifierPart)
    val fields = columns.collect {
      case c if c.name.nonEmpty =>
        val label = if plainLabel(c.name) then c.name else s"`${c.name}`"
        val tpe = if c.blank > 0 && c.tpe != "String" then s"Option[${c.tpe}]" else c.tpe
        s"$label: $tpe"
    }
    fields.mkString("type Row = (\n  ", ",\n  ", "\n)")
end CSVSniff

object CSVSniff:

  /** Detect separator and header position by the largest rectangular block:
    * the header is the first row of the longest run of consecutive rows with
    * the same cell count (>= 2 columns), scored by run length x width.
    */
  private[ntdataframe] def sniff(lines: Vector[String]): CSVSniff =
    require(lines.nonEmpty, "cannot sniff an empty CSV")
    val candidates = Vector(',', ';', '\t', '|').map(sep => CSVFormat(separator = sep))
    val scored = candidates.map { fmt =>
      val all = CSV.parseAll(lines, fmt)
      val (idx, run, width) = bestBlock(all)
      (fmt, all, idx, run, width)
    }
    // maxBy keeps the first of equal scores, so ',' wins ties
    val (fmt, all, idx, run, _) = scored.maxBy((_, _, _, run, width) => run * width)
    build(fmt, all, idx, run)

  private[ntdataframe] def sniff(lines: Vector[String], fmt: CSVFormat): CSVSniff =
    require(lines.nonEmpty, "cannot sniff an empty CSV")
    val all = CSV.parseAll(lines, fmt)
    val (idx, run, _) = bestBlock(all)
    build(fmt, all, idx, run)

  private def build(fmt: CSVFormat, all: Vector[IArray[String]], idx: Int, run: Int): CSVSniff =
    val (header, dataRows0, tail) =
      if run == 0 then (all.head, all.tail, Vector.empty) // no block: plain/1-column file
      else (all(idx), all.slice(idx + 1, idx + run), all.drop(idx + run))
    // an explicit format's footer/drop settings refine the next sniff round
    val footer = dataRows0.takeRight(fmt.footerRows)
    val dataRows = dataRows0.dropRight(fmt.footerRows)
    val rows = dataRows.filterNot(r => r.forall(_.trim.isEmpty) || fmt.dropRow(r))
    val doc = CSVDocument(all.take(idx), header, rows, footer ++ tail)
    val columns = Vector.tabulate(header.length) { i =>
      val values = rows.map(_(i))
      val nonBlank = values.filter(_.trim.nonEmpty)
      ColumnGuess(
        name = header(i).trim,
        tpe = guessType(nonBlank),
        blank = values.length - nonBlank.length,
        samples = nonBlank.distinct.take(3)
      )
    }
    CSVSniff(fmt, doc, columns)

  /** (headerIdx, runLength incl. header, width) of the best block. */
  private def bestBlock(all: Vector[IArray[String]]): (Int, Int, Int) =
    var bestIdx = 0
    var bestRun = 0
    var bestWidth = 1
    var i = 0
    while i < all.length do
      val w = all(i).length
      var j = i + 1
      while j < all.length && all(j).length == w do j += 1
      val run = j - i
      if w >= 2 && run * w > bestRun * bestWidth then
        bestIdx = i
        bestRun = run
        bestWidth = w
      i = j
    (bestIdx, bestRun, bestWidth)

  private def guessType(values: Vector[String]): String =
    import java.time.{LocalDate, YearMonth}
    def all(p: String => Boolean) = values.forall(v => p(v.trim))
    def parses(p: String => Any) = (v: String) => scala.util.Try(p(v)).isSuccess
    if values.isEmpty then "String"
    else if all(_.toIntOption.isDefined) then "Int"
    else if all(_.toLongOption.isDefined) then "Long"
    else if all(parses(BigDecimal(_))) then "BigDecimal"
    else if all(_.toBooleanOption.isDefined) then "Boolean"
    else if all(parses(LocalDate.parse)) then "LocalDate"
    else if all(parses(YearMonth.parse)) then "YearMonth"
    else "String"
end CSVSniff
