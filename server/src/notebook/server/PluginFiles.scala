package notebook.server

import java.nio.file.{Files, Path}

import notebook.core.Plugins

/** Serves frontend plugin bundles (TODO §8, tier 2) from the `--plugins`
  * directory: `GET /plugins/<id>/<file...>` maps to `<dir>/<id>/<file...>`,
  * where each `<id>` subdirectory holds a linked Scala.js ES module
  * (`main.js` plus any sibling chunks / source maps).
  *
  * Files are read fresh on every request and served `Cache-Control:
  * no-store`, so relinking a plugin while the server runs takes effect on
  * the next browser refresh. The directory is trusted (symlinks inside it
  * are followed — linking an id to a build output directory is the intended
  * dev loop); the URL is not: segments are validated lexically and the
  * resolved path must stay under `<dir>/<id>`.
  */
object PluginFiles:

  /** Resolve request path segments (after `/plugins/`) to a file under
    * `root`, or a reason it is refused / missing.
    */
  def resolve(root: Path, segments: List[String]): Either[String, Path] =
    segments match
      case id :: rest if rest.nonEmpty =>
        if !Plugins.validId(id) then Left(s"invalid plugin id: $id")
        else if !rest.forall(safeSegment) then Left("invalid path")
        else
          val base = root.resolve(id).normalize
          val target = rest.foldLeft(base)(_.resolve(_)).normalize
          if !target.startsWith(base) || target == base then Left("invalid path")
          else if !Files.isRegularFile(target) then Left(s"not found: ${segments.mkString("/")}")
          else Right(target)
      case _ => Left("expected /plugins/<id>/<file>")

  private def safeSegment(s: String): Boolean =
    s.nonEmpty && s != "." && s != ".." && !s.startsWith(".")
      && !s.exists(c => c == '/' || c == '\\' || c == ':' || c < ' ')

  /** ES modules must be served with a JavaScript MIME type or `import()`
    * refuses them.
    */
  def contentType(file: Path): String =
    val name = file.getFileName.toString
    name.substring(name.lastIndexOf('.') + 1).toLowerCase match
      case "js" | "mjs"   => "text/javascript; charset=utf-8"
      case "json" | "map" => "application/json; charset=utf-8"
      case "css"          => "text/css; charset=utf-8"
      case "html"         => "text/html; charset=utf-8"
      case "svg"          => "image/svg+xml"
      case "png"          => "image/png"
      case "wasm"         => "application/wasm"
      case _              => "application/octet-stream"

  /** Read a plugin file: (content type, bytes) or a 404 message. */
  def read(root: Option[Path], segments: List[String]): Either[String, (String, Array[Byte])] =
    root match
      case None => Left("no plugin directory configured (start the server with --plugins <dir>)")
      case Some(r) =>
        resolve(r, segments).flatMap { file =>
          try Right((contentType(file), Files.readAllBytes(file)))
          catch case e: java.io.IOException => Left(s"cannot read ${segments.mkString("/")}: ${e.getMessage}")
        }

  /** Plugin ids under `root` that have a `main.js` (for the startup log). */
  def installed(root: Path): Vector[String] =
    if !Files.isDirectory(root) then Vector.empty
    else
      val s = Files.list(root)
      try
        s.toArray.toVector
          .map(_.asInstanceOf[Path])
          .filter(p => Plugins.validId(p.getFileName.toString) && Files.isRegularFile(p.resolve("main.js")))
          .map(_.getFileName.toString)
          .sorted
      finally s.close()
