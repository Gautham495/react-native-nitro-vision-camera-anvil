package com.margelo.nitro.nitrovisioncameraanvil

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe list of JS listeners for one event type.
 *
 * [emit] calls the listeners on the calling thread. The recorder emits every event from
 * one single-thread executor, which is what keeps events in order.
 */
internal class AnvilListeners<Event> {
  private val listeners = CopyOnWriteArrayList<Pair<Long, (Event) -> Unit>>()
  private val nextId = AtomicLong(0)

  fun add(listener: (Event) -> Unit): VisionCameraAnvilListenerSubscription {
    val id = nextId.incrementAndGet()
    listeners.add(Pair(id, listener))
    return VisionCameraAnvilListenerSubscription { listeners.removeAll { it.first == id } }
  }

  fun emit(event: Event) {
    for (entry in listeners) {
      entry.second(event)
    }
  }
}
