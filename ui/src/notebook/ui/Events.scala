package notebook.ui

import scala.scalajs.js.timers
import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}
import org.scalajs.dom

import notebook.core.{WsCommand, WsEvent}
import notebook.core.Protocol.{wsCommandCodec, wsEventCodec}

/** The server-push channel: connects to `/api/events` and feeds every event
  * to [[Main.handleEvent]]. Reconnects with a short delay after a drop — but
  * like the heartbeat, a hidden tab doesn't retry; it reconnects the moment
  * it becomes visible again.
  */
object Events:

  private var socket: Option[dom.WebSocket] = None

  /** Send an urgent command over the socket. Returns false when the socket is
    * down — the caller falls back to HTTP. Commands ride the socket because a
    * browser can queue an HTTP cancel behind the very run it interrupts.
    */
  def send(command: WsCommand): Boolean = socket match
    case Some(ws) if ws.readyState == dom.WebSocket.OPEN =>
      try
        ws.send(writeToString(command))
        true
      catch case NonFatal(_) => false
    case _ => false

  /** Is the socket up? Streaming interactions (slider drags) check this so
    * they only stream when there is a lane to coalesce on — never over HTTP.
    */
  def connected: Boolean =
    socket.exists(_.readyState == dom.WebSocket.OPEN)

  def start(): Unit =
    connect()
    dom.document.addEventListener(
      "visibilitychange",
      (_: dom.Event) => if !dom.document.hidden && socket.isEmpty then connect()
    )

  private def connect(): Unit =
    val proto = if dom.window.location.protocol == "https:" then "wss" else "ws"
    val ws = new dom.WebSocket(s"$proto://${dom.window.location.host}/api/events")
    socket = Some(ws)
    ws.onmessage = e =>
      try Main.handleEvent(readFromString[WsEvent](e.data.asInstanceOf[String]))
      catch case NonFatal(_) => () // an unknown event (version skew) is not fatal
    ws.onclose = _ =>
      socket = None
      timers.setTimeout(2000) { if !dom.document.hidden && socket.isEmpty then connect() }
