package eu.kanade.tachiyomi.data.translation

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Coordinates cache clearing and durable cache/selection writes under a single atomic gate.
 *
 * Expensive work (network I/O, bitmap decode, layout, JSON serialization) and UI updates
 * must stay outside the lock. [currentEpoch] and [isCurrent] are lock-free and safe on the
 * main thread.
 *
 * [clear] increments the epoch both on entry (immediately invalidating lock-free checks) and
 * on exit (invalidating any task that started mid-clear and could have observed a half-deleted
 * cache).
 */
internal class VisionCacheGate {
    private val lock = ReentrantLock()
    private val epoch = AtomicLong(0L)

    fun currentEpoch(): Long = epoch.get()

    fun captureEpoch(): Long = epoch.get()

    fun isCurrent(expectedEpoch: Long): Boolean = epoch.get() == expectedEpoch

    fun <T> clear(action: () -> T): T = lock.withLock {
        epoch.incrementAndGet()
        try {
            action()
        } finally {
            epoch.incrementAndGet()
        }
    }

    fun commitIfCurrent(expectedEpoch: Long, action: () -> Unit): Boolean = lock.withLock {
        if (epoch.get() != expectedEpoch) return false
        action()
        true
    }
}
