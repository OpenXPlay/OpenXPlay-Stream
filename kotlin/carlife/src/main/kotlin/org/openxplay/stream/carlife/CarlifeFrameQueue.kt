// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-29

package org.openxplay.stream.carlife

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.openxplay.stream.core.VideoFormat
import org.openxplay.stream.core.VideoFrame

internal class PendingFrame(val frame: VideoFrame, val format: VideoFormat, val epoch: Long)

/**
 * Video waiting for the negotiated send cadence, bounded by media span, bytes and frame count.
 * A short frame limit reset the queue on every source burst and fed a loop of keyframe requests
 * and large IDR writes; the span bound absorbs bursts while still capping latency.
 */
internal class CarlifeFrameQueue(
    private val maxBytes: Long = 4L * 1024 * 1024,
    private val maxSpanUs: Long = 600_000,
    private val maxFrames: Int = 120,
) {
    enum class Limit { FRAMES, BYTES, SPAN }
    class Overflow(val limit: Limit, val bytes: Long, val spanUs: Long)
    /** [recovery]: the source should send a keyframe. [overflow]: the queue was reset first. */
    class Offer(val recovery: Boolean, val overflow: Overflow?)

    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val frames = ArrayDeque<PendingFrame>()
    private var bytes = 0L
    private var awaitingKeyframe = true
    private var dropped = 0L
    private var overflows = 0L

    init { require(maxBytes > 0 && maxSpanUs > 0 && maxFrames > 0) }

    fun offer(pending: PendingFrame): Offer = lock.withLock {
        val frame = pending.frame
        val size = frame.data.size.toLong()
        if (awaitingKeyframe && !frame.keyFrame && size <= maxBytes) {
            dropped++
            return Offer(true, null)
        }
        val queuedBytes = bytes + size
        val queuedSpan = spanTo(frame.ptsUs)
        val limit = when {
            queuedBytes > maxBytes -> Limit.BYTES
            frames.size >= maxFrames -> Limit.FRAMES
            queuedSpan > maxSpanUs -> Limit.SPAN
            else -> null
        }
        val overflow = limit?.let {
            resetLocked()
            overflows++
            Overflow(it, queuedBytes, queuedSpan)
        }
        if (size > maxBytes || (awaitingKeyframe && !frame.keyFrame)) {
            dropped++
            return Offer(true, overflow)
        }
        awaitingKeyframe = false
        frames.addLast(pending)
        bytes += size
        ready.signal()
        Offer(false, overflow)
    }

    fun poll(timeoutMs: Long): PendingFrame? = lock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (frames.isEmpty()) {
            if (remaining <= 0) return null
            remaining = ready.awaitNanos(remaining)
        }
        frames.removeFirst().also { bytes -= it.frame.data.size }
    }

    /** Drops everything queued; the next accepted frame must be a keyframe. */
    fun reset() = lock.withLock { resetLocked() }

    private fun resetLocked() {
        dropped += frames.size
        frames.clear()
        bytes = 0
        awaitingKeyframe = true
    }

    val size: Int get() = lock.withLock { frames.size }
    val droppedFrames: Long get() = lock.withLock { dropped }

    fun facts(): String = lock.withLock {
        val span = if (frames.size > 1) spanTo(frames.last().frame.ptsUs) else 0
        "dropped=$dropped queue=${frames.size} queueBytes=$bytes queueSpanMs=${span / 1_000} queueOverflows=$overflows"
    }

    private fun spanTo(newest: Long): Long {
        val oldest = frames.firstOrNull()?.frame?.ptsUs ?: return 0
        return if (newest > oldest) newest - oldest else 0
    }
}
