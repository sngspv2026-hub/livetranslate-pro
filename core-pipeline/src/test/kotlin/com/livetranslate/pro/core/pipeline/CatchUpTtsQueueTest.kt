package com.livetranslate.pro.core.pipeline

import com.livetranslate.pro.core.common.model.CatchUpPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchUpTtsQueueTest {

    @Test
    fun `SKIP_STALE drops phrases older than 3000ms and delivers freshest phrase`() {
        val q = CatchUpTtsQueue(maxCapacity = 6)
        q.enqueue(QueuedTtsPhrase(1, "Старая фраза 1", "ru", createdAtMs = 1000L))
        q.enqueue(QueuedTtsPhrase(2, "Старая фраза 2", "ru", createdAtMs = 2000L))
        q.enqueue(QueuedTtsPhrase(3, "Актуальная фраза 3", "ru", createdAtMs = 5500L))

        val task = q.dequeueNext(
            policy = CatchUpPolicy.SKIP_STALE,
            thresholdMs = 3000L,
            baseSpeed = 1.0f,
            nowMs = 6000L
        )
        assertNotNull(task)
        assertEquals(3L, task!!.phrase.id)
        assertEquals(2, task.droppedCount)
        assertEquals(2, q.totalDropped)
    }

    @Test
    fun `SPEED_UP_TTS keeps phrases and accelerates TTS rate when lagging over 3000ms`() {
        val q = CatchUpTtsQueue(maxCapacity = 6)
        q.enqueue(QueuedTtsPhrase(1, "Фраза 1", "ru", createdAtMs = 1000L))
        q.enqueue(QueuedTtsPhrase(2, "Фраза 2", "ru", createdAtMs = 3000L))

        val task = q.dequeueNext(
            policy = CatchUpPolicy.SPEED_UP_TTS,
            thresholdMs = 3000L,
            baseSpeed = 1.0f,
            nowMs = 5500L
        )
        assertNotNull(task)
        assertEquals(1L, task!!.phrase.id)
        assertEquals(0, task.droppedCount)
        assertTrue("Expected boosted TTS speed > 1.1x, got ${task.effectiveSpeed}", task.effectiveSpeed >= 1.15f)
        assertTrue("Expected capped speed <= 1.5x, got ${task.effectiveSpeed}", task.effectiveSpeed <= 1.50f)
    }
}
