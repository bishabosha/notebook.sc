package notebook.core

import scalanotation.{Readers, Writers}
import steps.result.Result

/** Workspaces persist as a vanilla `.scala` file containing a single
  * `val Workspace = (...)` declaration in scala-object-notation. Cacheable cell
  * outputs live next to it in a `<file>.cache/` directory keyed by content
  * hash (see [[Hashing]]), so the workspace file itself stays diffable.
  */
object WorkspaceFormat:
  val RootName = "Workspace"
  val PackageName = "workspace"

  def render(ws: Workspace): String =
    Writers.writeDeclPretty(RootName, ws, packageName = PackageName)

  def parse(text: String): Either[String, Workspace] =
    Readers.readDeclAs[Workspace](text, rootName = RootName, packageName = PackageName) match
      case Result.Ok(ws)   => Right(ws)
      case Result.Err(err) => Left(err.format)
