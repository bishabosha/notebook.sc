package workspace
val Workspace = (
  name = "demo",
  cells = Vector(
    (
      id = "c1",
      kind = (
        Text = null
      ),
      source = "# Welcome\nCells form a dependency DAG: run a cell and everything downstream re-evaluates."
    ),
    (
      id = "c2",
      kind = (
        Code = null
      ),
      source = "case class Point(label: String, x: Int, y: Int)\nval points = Vector(Point(\"a\", 10, 4), Point(\"b\", 20, 5))"
    ),
    (
      id = "c3",
      kind = (
        Code = null
      ),
      source = "val total = points.map(_.x).sum\ntotal * 2"
    ),
    (
      id = "c4",
      kind = (
        Code = null
      ),
      source = "val stuff = Vector.tabulate(5,5)((i,j) => (x = i, y = Point(label = \"foo\", x = j, y = j)))"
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
    )
  ),
  layouts = (
    notebook = Vector(
      "c1",
      "c2",
      "c3",
      "c4"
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
      )
    )
  )
)