package com.vick.toycamera.fusion

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Splits work over image rows across the CPU cores. Do not nest calls. */
internal object Parallel {
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    private val pool = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "fusion").apply { isDaemon = true }
    }

    fun rows(count: Int, body: (from: Int, to: Int) -> Unit) {
        if (count <= 16 || threads == 1) {
            body(0, count)
            return
        }
        // More chunks than threads, so slow cores do not hold up fast ones.
        val chunks = minOf(threads * 3, count)
        val tasks = List(chunks) { i ->
            Callable { body((count.toLong() * i / chunks).toInt(), (count.toLong() * (i + 1) / chunks).toInt()) }
        }
        try {
            pool.invokeAll(tasks).forEach { it.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}
