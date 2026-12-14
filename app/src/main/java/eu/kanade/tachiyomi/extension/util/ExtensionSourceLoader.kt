package eu.kanade.tachiyomi.extension.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

internal class ExtensionSourceLoader(
    private val timeoutMillis: Long = 3_000L,
    maxWorkers: Int = 8,
) {
    private val slots = Semaphore(maxWorkers)
    private val runningPackages = ConcurrentHashMap.newKeySet<PackageVersion>()

    suspend fun <T : Any> load(scope: CoroutineScope, pkg: PackageVersion, createSources: () -> T): T {
        check(runningPackages.add(pkg)) { "An earlier source initialization for ${pkg.name} is still running" }
        if (!slots.tryAcquire()) {
            runningPackages.remove(pkg)
            error("All extension source initialization workers are busy")
        }

        // Extension constructors can ignore interruption. Keep their lifetime separate from the
        // scan and count them against the worker limit until they actually exit.
        val worker = scope.async(Dispatchers.IO) { runInterruptible { createSources() } }
        worker.invokeOnCompletion {
            slots.release()
            runningPackages.remove(pkg)
        }
        return try {
            withTimeoutOrNull(timeoutMillis) { worker.await() }
                ?: error("Source initialization for ${pkg.name} exceeded ${timeoutMillis}ms")
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Source initialization for ${pkg.name} was cancelled", e)
        } finally {
            worker.cancel()
        }
    }

    data class PackageVersion(val name: String, val versionCode: Long, val isShared: Boolean)
}
