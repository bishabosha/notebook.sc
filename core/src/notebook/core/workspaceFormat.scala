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
      case Result.Err(err) => Left(err.format)
