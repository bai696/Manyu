// SPDX-License-Identifier: GPL-3.0-only
package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** Owns one visible-page task and one prefetch lane. Runs in the reader session's UI scope. */
internal class ManyuReaderQueue<Request, Key>(
    private val key: (Request) -> Key,
    private val foreground: suspend (Request, promoted: Boolean) -> Boolean,
    private val prefetch: suspend (Request, setPage: (Key?) -> Unit) -> Unit,
    private val stopping: (Job) -> Unit = {},
) {
    suspend fun run(requests: Flow<Request?>) = coroutineScope {
        val queueScope = this
        var visible: Job? = null
        var background: Job? = null
        var backgroundPage: Key? = null

        fun stop(job: Job?) {
            if (job?.isActive == true) {
                stopping(job)
                job.cancel()
            }
        }

        requests.collect { request ->
            visible?.cancel()
            val previous = background
            if (request == null) {
                stop(previous)
                return@collect
            }
            val promoted = previous?.isActive == true && backgroundPage == key(request)
            if (!promoted) stop(previous)
            visible = launch {
                if (!foreground(request, promoted)) return@launch
                // Keep a promoted prefetch and its chapter lease alive through the shared page operation.
                previous?.join()
                background = queueScope.launch {
                    try {
                        prefetch(request) { backgroundPage = it }
                    } finally {
                        backgroundPage = null
                    }
                }
            }
        }
    }
}
