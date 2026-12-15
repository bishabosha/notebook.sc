(
  name = "demo",
  cells = Vector(
    (
      id = "c1",
      kind = (
        Text = null
      ),
      source = "# exploring an unknown csv\n`statement.csv` sits next to this workspace (the kernel runs in this directory, so\nrelative paths work). It has the \"funny\" bank-export shape: metadata rows above the\nheader, a TOTAL row below the data. `CSV.sniff` detects the separator, locates the\nheader as the largest rectangular block, and guesses column types — enough to decide\na schema without reading the file in an editor.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2",
      kind = (
        Code = null
      ),
      source = "import proper.columns.CSV\n\nval lines = scala.io.Source.fromFile(\"statement.csv\").getLines().toList\nval sniffed = CSV.sniff(lines)\nsniffed.frame",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c3",
      kind = (
        Code = null
      ),
      source = "// the evidence per column: inferred type, blank cells, samples\nsniffed.columns",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c4",
      kind = (
        Code = null
      ),
      source = "import proper.columns.{CSV, CSVFormat}\n\n// the frame above ends in a TOTAL footer row -> sniff again without it\nval refined = CSV.sniff(lines, CSVFormat(footerRows = 1))\nrefined.schema",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c5",
      kind = (
        Code = null
      ),
      source = "import proper.columns.{DataFrame, CSVFormat}\nimport java.time.LocalDate\n\n// pasted from refined.schema: columns with blank cells are Option — blank parses\n// as None and shows as an empty cell\ntype Statement = (\n  `Booking Date`: LocalDate,\n  Text: String,\n  Debit: Option[BigDecimal],\n  Credit: Option[BigDecimal],\n  Balance: BigDecimal\n)\n\nval statement = DataFrame.readCSV[Statement](lines, CSVFormat(footerRows = 1))\nstatement",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c6",
      kind = (
        Code = null
      ),
      source = "import proper.columns.{DataFrame, CSVFormat, DFCSVParser}\nimport proper.columns.DataFrame.{col, fun}\nimport java.time.LocalDate\n\n// here blank means \"no movement\", so zero is the better refinement: swap the\n// BigDecimal parser for one that reads blank cells as 0\ngiven DFCSVParser[BigDecimal] = DFCSVParser.bigDecimal.orBlank(BigDecimal(0))\n\ntype Movements = (`Booking Date`: LocalDate, Debit: BigDecimal, Credit: BigDecimal)\n\nval movements = DataFrame.readCSV[Movements](lines, CSVFormat(footerRows = 1))\nval withNet = movements.withColumns(\n  (net = fun((c: BigDecimal, d: BigDecimal) => c - d)(col.Credit, col.Debit))\n).columns((col.`Booking Date`, col.net))\nwithNet",
      managedBy = null,
      widget = null,
      registeredUnder = null
    )
  ),
  edges = Vector(
    (
      from = "c3",
      to = "c2"
    ),
    (
      from = "c4",
      to = "c2"
    ),
    (
      from = "c5",
      to = "c2"
    ),
    (
      from = "c6",
      to = "c2"
    )
  ),
  layouts = (
    notebook = Vector(
      "c1",
      "c2",
      "c3",
      "c4",
      "c5",
      "c6"
    ),
    graph = Vector(
      (
        id = "c1",
        x = 40.0,
        y = 40.0
      ),
      (
        id = "c2",
        x = 40.0,
        y = 160.0
      ),
      (
        id = "c3",
        x = 320.0,
        y = 160.0
      ),
      (
        id = "c4",
        x = 220.0,
        y = 280.0
      ),
      (
        id = "c5",
        x = 280.0,
        y = 360.0
      ),
      (
        id = "c6",
        x = 340.0,
        y = 440.0
      )
    )
  )
)