package notebook.core

import scalanotation.{Readers, Writers}
import steps.result.Result

/** Workspaces persist as a `<name>.notebook.sc` file whose entire contents are
  * a single scala-object-notation expression (no binding, no package). Cacheable
  * cell outputs live next to it in a `<file>.cache/` directory keyed by content
  * hash (see [[Hashing]]), so the workspace file itself stays diffable.
  */
object WorkspaceFormat:
  val Suffix = ".notebook.sc"

  def render(ws: Workspace): String =
    Writers.writePretty(ws)

  def parse(text: String): Either[String, Workspace] =
    Readers.readAs[Workspace](text) match
      case Result.Ok(ws)   => Right(ws)
      case Result.Err(err) =>
        // files written before cells carried widget metadata: scon 0.4.3
        // requires every field, so read the old shape and upgrade (next save
        // rewrites). Once a scon release ships DefaultValues/Configured
        // (post-0.4.3 on main), replace this with a configured ReadWriter on
        // Cell (`Defaults.derived` + `ReadWriter.configured.derived`).
        Legacy.parse(text).toRight(err.format)

  private object Legacy:
    import scalanotation.ReadWriter

    final case class LegacyCell(id: CellId, kind: CellKind, source: String) derives ReadWriter
    final case class LegacyWorkspace(
        name: String,
        cells: Vector[LegacyCell],
        edges: Vector[DagEdge],
        layouts: Layouts
    ) derives ReadWriter

    def parse(text: String): Option[Workspace] =
      Readers.readAs[LegacyWorkspace](text) match
        case Result.Ok(ws) =>
          Some(Workspace(ws.name, ws.cells.map(c => Cell(c.id, c.kind, c.source)), ws.edges, ws.layouts))
        case Result.Err(_) => None
