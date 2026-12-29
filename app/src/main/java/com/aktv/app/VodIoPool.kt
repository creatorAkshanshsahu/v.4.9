package com.aktv.app

import android.os.Build
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Shared, bounded, small-stack (256 KB) thread pools for VOD resolution, preflight probes, and TMDB shelf fetches.
 *
 * Replaces per-click `Executors.newFixedThreadPool(...)` bursts (which previously spawned 90+ 1 MB-stack threads
 * simultaneously on 32-bit Android TVs, causing `pthread_create` OOMs and GC stalls) with two permanent,
 * deadlock-free tiers:
 *  - [coordinator]: top-level provider fan-out (`OgNative.resolve`, `MoviePlayerActivity` server precheck).
 *  - [workers]: work-helping leaf & sub-provider execution ([mapParallel]) that never deadlocks at any nesting depth.
 */
internal object VodIoPool {

    private val is32Bit: Boolean = runCatching { Build.SUPPORTED_64_BIT_ABIS.isEmpty() }.getOrDefault(false)
    private const val STACK_BYTES = 256L * 1024L

    private fun smallStackFactory(prefix: String): ThreadFactory {
        val seq = AtomicInteger(1)
        return ThreadFactory { r ->
            Thread(null, r, "$prefix-${seq.getAndIncrement()}", STACK_BYTES).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    }

    /** Top-level resolver coordinator pool (never called recursively from inside itself). */
    val coordinator: ExecutorService = ThreadPoolExecutor(
        if (is32Bit) 5 else 8,
        if (is32Bit) 5 else 8,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        smallStackFactory("aktv-vod-coord")
    ).apply { allowCoreThreadTimeOut(true) }

    /** Shared leaf/sub-provider worker pool used by [mapParallel]. */
    val workers: ExecutorService = ThreadPoolExecutor(
        if (is32Bit) 7 else 12,
        if (is32Bit) 7 else 12,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        smallStackFactory("aktv-vod-work")
    ).apply { allowCoreThreadTimeOut(true) }

    fun <T> newCoordinatorCompletionService(): ExecutorCompletionService<T> =
        ExecutorCompletionService(coordinator)

    /**
     * Executes [items] in parallel up to [maxConcurrency] using work-helping:
     * the calling thread actively drains items alongside up to `maxConcurrency - 1` helper workers,
     * guaranteeing zero thread-pool starvation deadlocks even when nested 3+ levels deep.
     */
    fun <T, R> mapParallel(
        items: List<T>,
        timeoutMs: Long = 6_000L,
        maxConcurrency: Int = 6,
        transform: (T) -> R?
    ): List<R?> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) return listOf(runCatching { transform(items[0]) }.getOrNull())

        val n = items.size
        val results = AtomicReferenceArray<R?>(n)
        val cursor = AtomicInteger(0)
        val latch = CountDownLatch(n)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(50L))

        fun drainLoop() {
            while (System.nanoTime() < deadlineNs && !Thread.currentThread().isInterrupted) {
                val idx = cursor.getAndIncrement()
                if (idx >= n) break
                try {
                    results.set(idx, transform(items[idx]))
                } catch (_: Throwable) {
                    results.set(idx, null)
                } finally {
                    latch.countDown()
                }
            }
        }

        val helperCount = (n - 1).coerceAtMost((maxConcurrency - 1).coerceAtLeast(1))
        val helperFutures = ArrayList<java.util.concurrent.Future<*>>(helperCount)
        for (h in 0 until helperCount) {
            runCatching {
                helperFutures += workers.submit { drainLoop() }
            }
        }

        // Caller participates in draining work so nested mapParallel calls can never deadlock.
        drainLoop()

        val remainNs = deadlineNs - System.nanoTime()
        if (remainNs > 0L) {
            runCatching { latch.await(remainNs, TimeUnit.NANOSECONDS) }
        }
        if (latch.count > 0L) {
            for (f in helperFutures) {
                if (!f.isDone) f.cancel(true)
            }
        }
        return List(n) { i -> results.get(i) }
    }

    /** Submits independent callables to [workers] when the caller must poll completions incrementally. */
    fun <T> submitWorkers(tasks: List<Callable<T>>): List<java.util.concurrent.Future<T>> =
        tasks.map { workers.submit(it) }
}
