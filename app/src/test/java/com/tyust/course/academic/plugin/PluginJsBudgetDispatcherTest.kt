package com.tyust.course.academic.plugin

import com.tyust.course.academic.plugin.runtime.PluginJsBudgetDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class PluginJsBudgetDispatcherTest {
    @Test
    fun `suspended IO wait does not consume active JS execution budget`() = runBlocking {
        val rawExecutor = Executors.newSingleThreadExecutor()
        val executor = rawExecutor.asCoroutineDispatcher()
        try {
            val clockNanos = AtomicLong(0L)
            val budget = PluginJsBudgetDispatcher(executor, clockNanos::get)
            withContext(budget) {
                // Simulate 50ms of JS parsing before an async host HTTP call.
                clockNanos.addAndGet(50_000_000L)
                // Simulate a 30s network fallback wait on Dispatchers.IO.
                withContext(Dispatchers.IO) {
                    // Drain the single-threaded JS executor so exit() has recorded the suspension
                    // before the simulated I/O wait advances the fake clock on another thread.
                    rawExecutor.submit {}.get()
                    clockNanos.addAndGet(30_000_000_000L)
                }
                // Simulate 45ms of JS HTML parsing after the response arrives.
                clockNanos.addAndGet(45_000_000L)
            }
            assertEquals(95L, budget.usedMillis())
        } finally {
            executor.close()
        }
    }

    @Test
    fun `concurrent engines sharing one JS thread keep independent execution budgets`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val clockNanos = AtomicLong(0L)
            val budgetA = PluginJsBudgetDispatcher(executor, clockNanos::get)
            val budgetB = PluginJsBudgetDispatcher(executor, clockNanos::get)

            val taskA = async(budgetA) {
                clockNanos.addAndGet(20_000_000L)
                withContext(Dispatchers.IO) {
                    // Engine B spins for 2,000ms while Engine A is suspended on I/O.
                    withContext(budgetB) {
                        clockNanos.addAndGet(2_000_000_000L)
                    }
                }
                clockNanos.addAndGet(30_000_000L)
            }
            taskA.await()

            assertEquals(50L, budgetA.usedMillis())
            assertTrue(budgetB.usedMillis() >= 2_000L)
        } finally {
            executor.close()
        }
    }
}
