package com.aharou.feature.agent.domain.workflow

import android.os.SystemClock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class CompactionDeadline(
    val timeoutMs: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CompactionDeadline>

    private val started = now()
    private val reserve = (timeoutMs / 10).coerceAtMost(5_000)
    private class Value<T>(val value: T)

    private suspend fun <T> within(ms: Long, phase: String, block: suspend () -> T): T {
        if (timeoutMs == 0L) return block()
        if (ms <= 0) throw CompactionTimeout(phase)
        // 只消费本层计时器的取消；父任务取消会原样传播，不会被当成降级信号。
        val completed = withTimeoutOrNull(ms) { Value(block()) } ?: throw CompactionTimeout(phase)
        return completed.value
    }

    suspend fun <T> total(block: suspend () -> T): T = within(timeoutMs - (now() - started).coerceAtLeast(0), "total", block)

    suspend fun <T> prepare(block: suspend () -> T): T =
        within(minOf(timeoutMs / 4, 30_000, timeoutMs - (now() - started).coerceAtLeast(0)), "preparation", block)

    suspend fun <T> model(levelsLeft: Int, block: suspend () -> T): T {
        val remaining = timeoutMs - (now() - started).coerceAtLeast(0) - reserve
        return within(remaining / levelsLeft.coerceAtLeast(1), "summary", block)
    }
}

internal class CompactionTimeout(val phase: String) : IllegalStateException("Compaction $phase timeout")
