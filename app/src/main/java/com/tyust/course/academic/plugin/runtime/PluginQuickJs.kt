package com.tyust.course.academic.plugin.runtime

import com.dokar.quickjs.QuickJs
import com.tyust.course.academic.plugin.PluginErrorCode
import com.tyust.course.academic.plugin.PluginException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Tracks active execution time spent on the QuickJS dispatcher for a single engine, excluding time
 * spent suspended on host I/O (e.g. `Dispatchers.IO`) or waiting behind other engines.
 */
internal class PluginJsBudgetDispatcher(
    private val delegate: CoroutineDispatcher,
    private val clockNanos: () -> Long = System::nanoTime,
) : CoroutineDispatcher() {
    private val lock = Any()
    private var depth = 0
    private var activeStartNanos = 0L
    private var accumulatedNanos = 0L

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = delegate.isDispatchNeeded(context)

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        delegate.dispatch(context, Runnable {
            enter()
            try {
                block.run()
            } finally {
                exit()
            }
        })
    }

    private fun enter() = synchronized(lock) {
        if (depth++ == 0) activeStartNanos = clockNanos()
    }

    private fun exit() = synchronized(lock) {
        if (--depth == 0) {
            accumulatedNanos += (clockNanos() - activeStartNanos).coerceAtLeast(0L)
            activeStartNanos = 0L
        }
    }

    fun usedMillis(): Long = synchronized(lock) {
        val active = if (depth > 0) (clockNanos() - activeStartNanos).coerceAtLeast(0L) else 0L
        TimeUnit.NANOSECONDS.toMillis(accumulatedNanos + active)
    }
}

/**
 * QuickJS 1.0.15 keeps an unsynchronized process-wide JNI instance count and class cache.
 * Its per-engine locks do not protect those references from another engine's init/close.
 * Keep creation, evaluation, async JS continuations and disposal on one process-wide thread.
 * Suspended host I/O releases the thread, so independent engines can still make progress.
 */
internal object PluginQuickJs {
    private val dispatcher = Executors.newSingleThreadExecutor { task ->
        Thread(task, "PluginQuickJs").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    suspend fun <T> withEngine(block: suspend (QuickJs) -> T): T = withEngine(0L, block)

    // The engine must not escape this block. Blocking host calls belong on Dispatchers.IO;
    // every return into QuickJS, including cancellation cleanup, stays on this dispatcher.
    // `budgetMillis` bounds active JS-thread execution without penalizing async host/network waits.
    suspend fun <T> withEngine(budgetMillis: Long, block: suspend (QuickJs) -> T): T {
        val budget = PluginJsBudgetDispatcher(dispatcher)
        return withContext(budget) {
            val engine = try { QuickJs.create(budget) }
            catch (error: LinkageError) {
                throw PluginException(PluginErrorCode.RUNTIME_EXITED, "插件引擎无法初始化", error)
            }
            val closed = AtomicBoolean(false)
            val watchdog = if (budgetMillis > 0L) launch(Dispatchers.Default) {
                while (isActive && !closed.get()) {
                    val remaining = budgetMillis - budget.usedMillis()
                    if (remaining <= 0L) {
                        if (!closed.get()) runCatching { engine.interruptEvaluation() }
                        break
                    }
                    delay(remaining.coerceIn(25L, 100L))
                }
            } else null
            try {
                block(engine)
            } finally {
                closed.set(true)
                withContext(NonCancellable) { watchdog?.cancelAndJoin() }
                engine.close()
            }
        }
    }
}
