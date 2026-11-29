package app.tapir.agent.pilot

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.SelectBuilder
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicLong

/**
 * The user's messages, in order. [clear] drops everything sent before it (a stop), without
 * touching the channel from another thread.
 */
internal class Inbox {
    private class Message(val text: String, val epoch: Long)

    private val channel = Channel<Message>(Channel.UNLIMITED)
    private val epoch = AtomicLong()

    /** Any thread. */
    fun send(text: String) {
        channel.trySend(Message(text, epoch.get()))
    }

    /** Any thread. */
    fun clear() {
        epoch.incrementAndGet()
    }

    fun currentEpoch(): Long = epoch.get()

    /** The next waiting message, if any. */
    fun poll(): String? {
        while (true) {
            val m = channel.tryReceive().getOrNull() ?: return null
            if (m.epoch == epoch.get()) return m.text
        }
    }

    /** Adds "a message arrived" to a select; [block] gets null for a message dropped by [clear]. */
    fun <R> onMessage(builder: SelectBuilder<R>, block: suspend (String?) -> R) {
        with(builder) { channel.onReceive { m -> block(m.text.takeIf { m.epoch == epoch.get() }) } }
    }

    sealed interface Answer<out T> {
        data class Ui<T>(val value: T) : Answer<T>
        data class Typed(val text: String) : Answer<Nothing>
    }

    /** Whichever comes first: [asked] completes, or the user types a message (consumed only if chosen). */
    suspend fun <T> race(asked: Deferred<T>): Answer<T> {
        while (true) {
            val r: Answer<T>? = select {
                asked.onAwait { Answer.Ui(it) }
                channel.onReceive { m -> if (m.epoch == epoch.get()) Answer.Typed(m.text) else null }
            }
            if (r != null) return r
        }
    }
}
