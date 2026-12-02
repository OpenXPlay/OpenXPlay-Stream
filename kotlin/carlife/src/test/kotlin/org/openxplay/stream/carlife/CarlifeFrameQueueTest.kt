// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-29

package org.openxplay.stream.carlife

import org.openxplay.stream.core.*
import kotlin.test.*
import org.junit.jupiter.api.Test

class CarlifeFrameQueueTest {
    private val format = testFormat()
    private fun frame(ptsMs: Long, key: Boolean = false, size: Int = 100) = PendingFrame(
        VideoFrame(ScreenId.MAIN, SessionId(1), ByteArray(size), ptsMs * 1_000, key, 0), format, 0)

    @Test fun waitsForAKeyframeAndAsksForOne() {
        val queue = CarlifeFrameQueue()
        assertTrue(queue.offer(frame(0)).recovery)
        assertFalse(queue.offer(frame(16, key = true)).recovery)
        assertFalse(queue.offer(frame(33)).recovery)
        assertEquals(2, queue.size)
        assertEquals(1, queue.droppedFrames)
    }

    @Test fun absorbsABurstWithinTheSpanLimit() {
        val queue = CarlifeFrameQueue()
        queue.offer(frame(0, key = true))
        // Sixty frames arriving at once, as a Wi-Fi batch or a 60 fps source against 30 fps pacing.
        for (index in 1 until 30) assertNull(queue.offer(frame(index * 16L)).overflow)
        assertEquals(30, queue.size)
        assertEquals(0, queue.droppedFrames)
        assertEquals(0L, queue.poll(0)!!.frame.ptsUs)
    }

    @Test fun spanOverflowResetsAndKeepsAnIncomingKeyframe() {
        val queue = CarlifeFrameQueue(maxSpanUs = 100_000)
        queue.offer(frame(0, key = true))
        queue.offer(frame(50))
        val keyed = queue.offer(frame(150, key = true))
        assertEquals(CarlifeFrameQueue.Limit.SPAN, keyed.overflow?.limit)
        assertFalse(keyed.recovery)
        assertEquals(1, queue.size)
        assertTrue(queue.facts().contains("queueOverflows=1"))

        queue.offer(frame(200))
        val delta = queue.offer(frame(300))
        assertEquals(CarlifeFrameQueue.Limit.SPAN, delta.overflow?.limit)
        assertTrue(delta.recovery)
        assertEquals(0, queue.size)
    }

    @Test fun byteAndFrameLimits() {
        val bytes = CarlifeFrameQueue(maxBytes = 250)
        bytes.offer(frame(0, key = true))
        bytes.offer(frame(1))
        assertEquals(CarlifeFrameQueue.Limit.BYTES, bytes.offer(frame(2)).overflow?.limit)
        val frames = CarlifeFrameQueue(maxFrames = 2)
        frames.offer(frame(0, key = true))
        frames.offer(frame(1))
        assertEquals(CarlifeFrameQueue.Limit.FRAMES, frames.offer(frame(2)).overflow?.limit)
        assertTrue(CarlifeFrameQueue(maxBytes = 50).offer(frame(0, key = true)).recovery, "an oversized frame is dropped")
    }

    @Test fun pollTimesOutWhenEmpty() {
        assertNull(CarlifeFrameQueue().poll(1))
    }
}
