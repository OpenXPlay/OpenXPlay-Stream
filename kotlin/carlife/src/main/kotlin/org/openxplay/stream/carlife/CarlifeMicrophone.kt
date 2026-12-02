// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-27

package org.openxplay.stream.carlife

import org.openxplay.stream.core.AudioCodec
import org.openxplay.stream.core.ControlEvent
import org.openxplay.stream.core.MicRequest
import org.openxplay.stream.core.Origin
import org.openxplay.stream.core.audio.PcmResampler

/** Converts and frames the head unit's 16 kHz mono S16LE microphone stream. */
internal class CarlifeMicrophone(val request: MicRequest, private val origin: Origin) {
    private val resampler = PcmResampler(16_000, 1, request.sampleRate, request.channels)
    private val frameProduct = request.sampleRate.toLong() * request.frameMs
    private val bytesPerSample = request.channels * 2
    private var framePhase = 0L
    private var samplesSent = 0L
    private var pending = byteArrayOf()

    fun append(pcm: ByteArray, emit: (ControlEvent.MicPacket) -> Unit) {
        val converted = resampler.process(pcm)
        val data = pending + converted
        var offset = 0
        while (true) {
            val phase = frameProduct + framePhase
            val samples = phase / 1_000
            val bytes = samples * bytesPerSample
            if (bytes > data.size - offset) break
            val end = offset + bytes.toInt()
            val ptsUs = samplesSent * 1_000_000 / request.sampleRate
            emit(ControlEvent.MicPacket(request.stream, data.copyOfRange(offset, end), ptsUs, origin))
            offset = end
            samplesSent += samples
            framePhase = phase % 1_000
        }
        pending = data.copyOfRange(offset, data.size)
    }

    companion object {
        fun accepts(request: MicRequest): Boolean =
            request.codec == AudioCodec.PCM_S16LE && request.sampleRate in 8_000..48_000 &&
                request.channels in 1..2 && request.frameMs > 0 &&
                (request.sampleRate.toLong() * request.frameMs + 999) / 1_000 <= Int.MAX_VALUE / (request.channels * 2)
    }
}
