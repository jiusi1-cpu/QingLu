package com.literec

import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** The owner schedules and invalidates work on the same thread that receives results. */
internal class DurationJobs(private val deliver: (Runnable) -> Unit) {
    private val worker = ThreadPoolExecutor(1, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
        allowCoreThreadTimeOut(true)
    }
    private val pending = HashMap<String, FutureTask<Unit>>()
    @Volatile private var generation = 0
    private var closed = false

    fun submit(key: String, load: () -> Long, apply: (Long) -> Unit) {
        if (closed || pending.containsKey(key)) return
        val requested = generation
        val task = FutureTask<Unit> {
            if (requested != generation) return@FutureTask
            val duration = load()
            if (requested == generation) deliver(Runnable {
                if (requested == generation) {
                    pending.remove(key)
                    apply(duration)
                }
            })
        }
        pending[key] = task
        worker.execute(task)
    }

    fun cancelPending() {
        generation++
        for (task in pending.values) task.cancel(true)
        pending.clear()
        worker.purge()
    }

    fun close() {
        closed = true
        cancelPending()
        worker.shutdownNow()
    }
}
