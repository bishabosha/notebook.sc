package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

/** Follows a worksheet file edited outside the notebook (an editor, git, a
  * formatter): when its text changes, the notebook reloads it and — in `Run`
  * mode — re-runs the cells the edit touched.
  *
  * Polls rather than using `WatchService`: one file, and on macOS the JDK's
  * watch service is itself a slow poller. A change is acted on only once the
  * text has been the same for two consecutive polls, so a half-written file
  * (editors truncate, then write) is never loaded.
  */
final class WorksheetWatcher(
    file: Path,
    service: WorkspaceService,
    mode: WorksheetWatcher.Mode,
    intervalMs: Long = 400
):
  import WorksheetWatcher.Mode

  @volatile private var running = true

  def stop(): Unit = running = false

  def start(): Unit =
    if mode != Mode.Off then
      val t = Thread(() => loop(), "worksheet-watcher")
      t.setDaemon(true)
      t.start()

  private def read(): Option[String] =
    try
      if Files.isRegularFile(file) then Some(Files.readString(file, StandardCharsets.UTF_8))
      else None // deleted or mid-rename: keep what we have
    catch case NonFatal(_) => None

  private def loop(): Unit =
    var candidate: Option[String] = None
    while running do
      try
        Thread.sleep(intervalMs)
        val known = service.knownDiskText
        read() match
          case Some(text) if !known.contains(text) =>
            if candidate.contains(text) then
              candidate = None
              service.reloadFromDisk(text).foreach { reloaded =>
                println(
                  s"[server] ${file.getFileName} changed on disk: ${reloaded.touched.length} cell(s) updated" +
                    (if reloaded.conflicts.isEmpty then ""
                     else s", notebook version kept for ${reloaded.conflicts.mkString(", ")}")
                )
                if mode == Mode.Run then service.runTouched(reloaded.touched)
              }
            else candidate = Some(text) // confirm on the next poll
          case _ => candidate = None
      catch
        case _: InterruptedException => running = false
        case NonFatal(e)             => System.err.println(s"[server] worksheet watcher: $e")

object WorksheetWatcher:
  enum Mode:
    /** reload, then re-run the cells the edit touched (and their dependents) */
    case Run
    /** reload only: touched cells go stale until run by hand */
    case Reload
    /** never look at the file after start-up (saving still checks it) */
    case Off

  def parseMode(s: String): Either[String, Mode] = s.toLowerCase match
    case "run"    => Right(Mode.Run)
    case "reload" => Right(Mode.Reload)
    case "off"    => Right(Mode.Off)
    case other    => Left(s"--watch must be run, reload or off (got '$other')")
