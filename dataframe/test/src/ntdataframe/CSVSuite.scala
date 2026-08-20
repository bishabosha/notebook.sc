package ntdataframe

import ntdataframe.DataFrame.col

/** Real-world CSV shapes: metadata preludes, total footers, `;` separators,
  * bank-style nested quotes, BOM. Fixtures mirror (anonymized) bank exports.
  */
class CSVSuite extends munit.FunSuite:

  test("parseLine: standard double-quote escaping"):
    val cells = CSV.parseLine("""a,"x ""quoted"" y",c""")
    assertEquals(cells.toList, List("a", """x "quoted" y""", "c"))

  test("parseLine: bank-style nested quotes close only on quote+separator"):
    val fmt = CSVFormat(allowNestedQuotes = true)
    val cells = CSV.parseLine("""30.04.2025,"TWINT ,Polent'amo "1110" Morges ",14.00""", fmt)
    assertEquals(cells.toList, List("30.04.2025", """TWINT ,Polent'amo "1110" Morges """, "14.00"))

  test("parseLine: strips BOM"):
    assertEquals(CSV.parseLine("﻿Created on 13.05.2025").toList, List("Created on 13.05.2025"))

  // shaped like a Credit Suisse account export
  val creditSuisseShaped = List(
    "﻿Created on 13.05.2025 16:52:42 CEST",
    "Search Bookings",
    "Account,\"Private account CSX,CH00 0000 0000 0000 0000 0,Jane Doe, Lausanne\"",
    "Balance,\"46,169.31 CHF\"",
    "Bookings",
    "Booking Date,Text,Debit,Credit,Balance",
    "30.04.2025,\"Provisional Booking blah \",1.00,,",
    "30.04.2025,\"TWINT Payment ,SBB Mobile 3000 Bern ,of 29.04.25 at 11:36 \",2.30,,46865.16",
    "29.04.2025,\"Payment ,Coop 1000 Lausanne \",14.00,,",
    "TOTAL OF COLUMN,,5817.62,8235.00,"
  )

  test("document: prelude, located header, dropped rows, footer"):
    val fmt = CSVFormat(
      allowNestedQuotes = true,
      footerRows = 1,
      dropRow = row => row.exists(_.contains("Provisional Booking"))
    )
    val doc = CSV.document(
      creditSuisseShaped,
      requiredColumns = Seq("Booking Date", "Text", "Debit", "Credit", "Balance"),
      fmt
    )
    assertEquals(doc.prelude.length, 5)
    assertEquals(doc.prelude(3).toList, List("Balance", "46,169.31 CHF"))
    assertEquals(doc.header.toList, List("Booking Date", "Text", "Debit", "Credit", "Balance"))
    assertEquals(doc.rows.length, 2)
    assertEquals(doc.rows(0)(2), "2.30")
    assertEquals(doc.footer.length, 1)
    assertEquals(doc.footer(0)(0), "TOTAL OF COLUMN")

  // shaped like a UBS transaction export: ; separator, key-value prelude,
  // blank line before the header, trailing ; on every row
  val ubsShaped = List(
    "Account number:;1234567890;",
    "IBAN:;CH00 0000 0000 0000 0000 0;",
    "Closing balance:;850.75;",
    "Valued in:;CHF;",
    ";",
    "Trade date;Trade time;Value date;Currency;Debit;Credit;Description1;",
    "2025-01-02;09:30:00;2025-01-02;CHF;50.00;;Coffee & More;",
    "2025-01-05;14:15:00;2025-01-05;CHF;125.50;;Grocery Store;"
  )

  test("document: semicolon separator with blank row before header"):
    val fmt = CSVFormat(separator = ';')
    val doc = CSV.document(ubsShaped, Seq("Trade date", "Currency", "Debit"), fmt)
    assertEquals(doc.prelude.length, 5)
    assertEquals(doc.prelude(2).toList, List("Closing balance:", "850.75", ""))
    assertEquals(doc.rows.length, 2)
    assertEquals(doc.rows(1)(4), "125.50")

  test("typed readCSV locates the header behind a metadata prelude"):
    type Schema = (`Trade date`: String, Currency: String, Debit: Double)
    val df = DataFrame.readCSV[Schema](ubsShaped, CSVFormat(separator = ';'))
    assertEquals(df.len, 2)
    assertEquals(df.columnNames.toList, List("Trade date", "Currency", "Debit"))
    val debits = Seq.from(df.materialiseRows.map(_.Debit))
    assertEquals(debits, Seq(50.00, 125.50))

  test("typed readCSV over a credit-suisse shaped document"):
    type Schema = (`Booking Date`: String, Text: String, Debit: String)
    val fmt = CSVFormat(
      allowNestedQuotes = true,
      footerRows = 1,
      dropRow = row => row.exists(_.contains("Provisional Booking"))
    )
    val df = DataFrame.readCSV[Schema](creditSuisseShaped, fmt)
    assertEquals(df.len, 2)
    val texts = Seq.from(df.materialiseRows.map(_.Text))
    assert(texts(1).startsWith("Payment ,Coop"))

  test("plain CSVs still read with the first row as header"):
    val plain = List("a,b", "1,x", "2,y")
    type S = (a: Int, b: String)
    val df = DataFrame.readCSV[S](plain)
    assertEquals(df.len, 2)
    val any = DataFrame.readAnyCSV(plain.iterator)
    assertEquals(any.len, 2)

class CSVSniffSuite extends munit.FunSuite:

  val ubsShaped2 = List(
    "Account number:;1234567890;",
    "IBAN:;CH00 0000 0000 0000 0000 0;",
    "Closing balance:;850.75;",
    "Valued in:;CHF;",
    ";",
    "Trade date;Trade time;Value date;Currency;Debit;Credit;Description1;",
    "2025-01-02;09:30:00;2025-01-02;CHF;50.00;;Coffee & More;",
    "2025-01-05;14:15:00;2025-01-05;CHF;125.50;;Grocery Store;",
    "2025-01-09;10:00:00;2025-01-09;CHF;30.25;;Kiosk;"
  )

  test("sniff detects separator and header behind a metadata prelude"):
    val sniffed = CSV.sniff(ubsShaped2)
    assertEquals(sniffed.format.separator, ';')
    assertEquals(sniffed.document.prelude.length, 5)
    assertEquals(sniffed.document.rows.length, 3)
    val byName = sniffed.columns.map(c => c.name -> c).toMap
    assertEquals(byName("Debit").tpe, "BigDecimal")
    assertEquals(byName("Trade date").tpe, "LocalDate")
    assertEquals(byName("Currency").tpe, "String")
    assertEquals(byName("Credit").blank, 3)

  test("sniff schema is a pasteable named tuple; blanks fall back to String"):
    val schema = CSV.sniff(ubsShaped2).schema
    assert(schema.startsWith("type Row = ("), schema)
    assert(schema.contains("`Trade date`: LocalDate"), schema)
    assert(schema.contains("Debit: BigDecimal"), schema)
    assert(schema.contains("Credit: String"), schema) // all blank
    assert(!schema.contains("``"), schema) // unnamed trailing column skipped

  test("sniff with explicit format for bank-style nested quotes"):
    val cs = List(
      "Created on 13.05.2025 16:52:42 CEST",
      "Bookings",
      "Booking Date,Text,Debit,Credit,Balance",
      "30.04.2025,\"TWINT ,Shop \"1003\" Lausanne \",2.30,,46865.16",
      "29.04.2025,\"Payment ,Coop 1000 Lausanne \",14.00,,",
      "TOTAL OF COLUMN,,16.30,,"
    )
    val sniffed = CSV.sniff(cs, CSVFormat(allowNestedQuotes = true))
    assertEquals(sniffed.document.prelude.length, 2)
    assertEquals(sniffed.document.rows.length, 3) // incl. the TOTAL row: exploring, not cleaning
    assert(sniffed.document.rows(0)(1).contains("\"1003\""))
    assertEquals(sniffed.frame.len, 3)
    assertEquals(sniffed.frame.columnNames.toList,
      List("Booking Date", "Text", "Debit", "Credit", "Balance"))

  test("sniff of a plain CSV: header row 0, typed columns"):
    val sniffed = CSV.sniff(List("a,b,when", "1,x,2024-01-05", "2,y,2024-02-11"))
    assertEquals(sniffed.format.separator, ',')
    assertEquals(sniffed.document.prelude.length, 0)
    assertEquals(sniffed.columns.map(_.tpe).toList, List("Int", "String", "LocalDate"))

  test("re-sniffing with footerRows sharpens type inference"):
    val cs = List(
      "Bookings",
      "Booking Date,Amount,Balance",
      "2026-08-14,4.50,12345.67",
      "2026-08-13,88.20,7350.17",
      "TOTAL OF COLUMN,92.70,"
    )
    val first = CSV.sniff(cs)
    // the TOTAL row pollutes Booking Date and blanks Balance
    assertEquals(first.columns.map(_.tpe).toList, List("String", "BigDecimal", "BigDecimal"))
    assert(first.schema.contains("Balance: Option[BigDecimal]"), first.schema) // blank cell -> Option in schema
    val refined = CSV.sniff(cs, CSVFormat(footerRows = 1))
    assertEquals(refined.columns.map(_.tpe).toList, List("LocalDate", "BigDecimal", "BigDecimal"))
    assertEquals(refined.document.footer.length, 1)

  test("Option columns and orBlank refine blank cells"):
    val csv = List(
      "date,debit,credit",
      "2026-08-14,4.50,",
      "2026-08-13,,5000.00"
    )
    type S = (date: String, debit: Option[BigDecimal], credit: Option[BigDecimal])
    val df = DataFrame.readCSV[S](csv)
    assertEquals(
      Seq.from(df.materialiseRows.map(_.debit)),
      Seq(Some(BigDecimal("4.50")), None)
    )
    assertEquals(df.rowStrings(1, 2).head.toList, List("2026-08-13", "", "5000.00"))

    locally:
      type S2 = (date: String, debit: BigDecimal, credit: BigDecimal)
      given DFCSVParser[BigDecimal] = DFCSVParser.bigDecimal.orBlank(BigDecimal(0))
      val df2 = DataFrame.readCSV[S2](csv)
      assertEquals(
        Seq.from(df2.materialiseRows.map(_.credit)),
        Seq(BigDecimal(0), BigDecimal("5000.00"))
      )
