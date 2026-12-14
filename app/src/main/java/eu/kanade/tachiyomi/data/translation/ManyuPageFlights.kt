// SPDX-License-Identifier: GPL-3.0-only
package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Shares one page operation between readers without serializing unrelated pages. */
internal class ManyuPageFlights<K, V> {
    private val active = mutableMapOf<K, CompletableDeferred<V>>()

    suspend fun run(key: K, operation: suspend () -> V): V {
        while (true) {
            currentCoroutineContext().ensureActive()
            val ticket = CompletableDeferred<V>()
            val existing = synchronized(active) {
                active[key] ?: run {
                    active[key] = ticket
                    null
                }
            }
            if (existing != null) {
                try {
                    return existing.await()
                } catch (e: CancellationException) {
                    // The owner may have left the reader while this reader is still interested.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                return operation().also(ticket::complete)
            } catch (e: Throwable) {
                synchronized(active) {
                    // Release ownership before waking a surviving waiter after cancellation.
                    active.remove(key)
                }
                ticket.completeExceptionally(e)
                throw e
            } finally {
                synchronized(active) { active.remove(key, ticket) }
            }
        }
    }
}
