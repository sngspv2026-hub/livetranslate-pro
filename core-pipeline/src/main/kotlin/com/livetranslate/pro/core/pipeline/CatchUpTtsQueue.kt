package com.livetranslate.pro.core.pipeline

import com.livetranslate.pro.core.common.model.CatchUpPolicy

data class QueuedTtsPhrase(
    val id: Long,
    val text: String,
    val language: String,
    val createdAtMs: Long
)

data class DequeuedTtsTask(
    val phrase: QueuedTtsPhrase,
    val effectiveSpeed: Float,
    val droppedCount: Int
)

/**
 * Bounded Catch-Up TTS queue:
 * - Prevents unbounded backlog when continuous speech is faster than playback.
 * - If oldest queued phrase lags behind live speech by > `thresholdMs` (default 3000 ms):
 *   - `SKIP_STALE`: drops stale intermediate phrases and immediately delivers the freshest phrase.
 *   - `SPEED_UP_TTS`: keeps phrases (bounded to `maxCapacity`) and accelerates TTS rate proportionally up to 1.45x.
 */
class CatchUpTtsQueue(
    private val maxCapacity: Int = 6
) {
    private val queue = ArrayDeque<QueuedTtsPhrase>(maxCapacity)
    var totalDropped: Int = 0
        private set

    @Synchronized
    fun enqueue(phrase: QueuedTtsPhrase): Int {
        var dropped = 0
        while (queue.size >= maxCapacity) {
            queue.removeFirst()
            dropped++
            totalDropped++
        }
        queue.addLast(phrase)
        return dropped
    }

    @Synchronized
    fun dequeueNext(
        policy: CatchUpPolicy,
        thresholdMs: Long,
        baseSpeed: Float,
        nowMs: Long = System.currentTimeMillis()
    ): DequeuedTtsTask? {
        if (queue.isEmpty()) return null
        var droppedNow = 0

        if (policy == CatchUpPolicy.SKIP_STALE) {
            while (queue.size > 1) {
                val head = queue.first()
                if (nowMs - head.createdAtMs > thresholdMs) {
                    queue.removeFirst()
                    droppedNow++
                    totalDropped++
                } else {
                    break
                }
            }
            val next = queue.removeFirst()
            return DequeuedTtsTask(next, baseSpeed.coerceIn(0.6f, 1.8f), droppedNow)
        }

        // SPEED_UP_TTS policy
        val next = queue.removeFirst()
        val lagMs = (nowMs - next.createdAtMs).coerceAtLeast(0L)
        val effectiveSpeed = if (lagMs > thresholdMs || queue.size >= 2) {
            val boost = ((lagMs - thresholdMs).coerceAtLeast(0L) / 4000f).coerceIn(0.15f, 0.40f)
            (baseSpeed + boost).coerceIn(baseSpeed, 1.50f)
        } else {
            baseSpeed.coerceIn(0.6f, 1.8f)
        }
        return DequeuedTtsTask(next, effectiveSpeed, droppedNow)
    }

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun clear() {
        queue.clear()
    }
}
