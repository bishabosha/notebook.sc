package notebook.server

import java.util.concurrent.{CopyOnWriteArrayList, LinkedBlockingQueue}

import com.github.plokhotnyuk.jsoniter_scala.core.writeToString

import notebook.core.WsEvent
import notebook.core.Protocol.wsEventCodec

/** Broadcasts server-push events to every connected WebSocket. Publishing
  * never blocks: each subscriber has a bounded queue and a client too slow to
  * drain it simply loses events — the request/response API remains
  * authoritative, push is progress reporting.
  */
final class EventHub:

  private val subscribers = CopyOnWriteArrayList[LinkedBlockingQueue[String]]()

  def publish(event: WsEvent): Unit =
    if !subscribers.isEmpty then
      val encoded = writeToString(event)
      subscribers.forEach(q => q.offer(encoded))

  def subscribe(): LinkedBlockingQueue[String] =
    val q = LinkedBlockingQueue[String](1024)
    subscribers.add(q)
    q

  def unsubscribe(q: LinkedBlockingQueue[String]): Unit =
    subscribers.remove(q)

  def subscriberCount: Int = subscribers.size
