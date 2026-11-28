// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-27

package org.openxplay.stream.carlife

import org.junit.jupiter.api.Test
import org.openxplay.stream.core.*
import kotlin.test.*

class CarlifeAudioTest {
    private class Fixture {
        var nanos = 0L
        val messages = mutableListOf<CarlifeMessage>()
        val audio = CarlifeAudio({ channel, id, data ->
            messages += CarlifeMessage(channel, id, data)
            true
        }, { nanos })

        fun format(role: AudioRole, rate: Int = 16_000, channels: Int = 1) {
            audio.format(7, AudioFormat(7, role, AudioCodec.PCM_S16LE, rate, channels))
        }

        fun packet(data: ByteArray) = audio.packet(AudioPacket(7, SessionId(1), data, 0))
    }

    @Test fun sendsTheLaneForEachRole() {
        val protocol = mapOf(
            AudioRole.MEDIA to listOf(3, 196609, 196614, 196610),
            AudioRole.ALERT to listOf(4, 262145, 262147, 262146),
            AudioRole.OTHER to listOf(4, 262145, 262147, 262146),
            AudioRole.VOICE to listOf(5, 327682, 327683, 327684),
            AudioRole.TELEPHONY to listOf(5, 327682, 327683, 327684),
        )
        for ((role, ids) in protocol) {
            val (channel, init, data, end) = ids
            val fixture = Fixture()
            fixture.format(role, rate = 44_101, channels = 2)
            val pcm = ByteArray(16_387) { 1 }
            fixture.packet(pcm)
            fixture.audio.format(7, null)

            val messages = fixture.messages
            assertTrue(messages.all { it.channel == channel })
            assertEquals(init, messages.first().id)
            assertEquals(end, messages.last().id)
            val format = Proto.parse(messages.first().payload)
            assertEquals(listOf(44_101L, 2L, 16L), (1..3).map { format.number(it) })
            val chunks = messages.drop(1).dropLast(1)
            assertTrue(chunks.all { it.id == data && it.payload.size % 4 == 0 && it.payload.size <= 7_056 })
            assertContentEquals(pcm.copyOf(16_384), chunks.flatMap { it.payload.asIterable() }.toByteArray())
        }
    }

    @Test fun promptOpensOnSoundAndPadsOnAnIdleTick() {
        val fixture = Fixture()
        fixture.format(AudioRole.ALERT)
        fixture.packet(ByteArray(320))
        assertTrue(fixture.messages.isEmpty())
        val sound = ByteArray(320) { 1 }
        fixture.packet(sound)
        fixture.nanos = 799_999_999
        fixture.audio.tick()
        assertEquals(listOf(262145, 262147), fixture.messages.map { it.id })
        fixture.nanos++
        fixture.audio.tick()

        assertEquals(262146, fixture.messages.last().id)
        val data = fixture.messages.filter { it.id == 262147 }.flatMap { it.payload.asIterable() }.toByteArray()
        assertContentEquals(sound.copyOf(16_384), data)
    }

    @Test fun aSilentVoicePacketClosesTheLaneAfterTwoSeconds() {
        val fixture = Fixture()
        fixture.format(AudioRole.VOICE)
        fixture.packet(byteArrayOf(100, 0))
        fixture.nanos = 1_999_999_999
        fixture.packet(byteArrayOf(0, 0))
        assertEquals(327683, fixture.messages.last().id)
        fixture.nanos++
        fixture.packet(byteArrayOf(0, 0))
        assertEquals(327684, fixture.messages.last().id)
    }

    @Test fun permanentFocusLossHoldsMusicUntilPlayOrANewMediaStream() {
        val fixture = Fixture()
        fixture.format(AudioRole.MEDIA)
        fixture.packet(byteArrayOf(0, 0))
        assertTrue(fixture.audio.carriesMusic)
        assertTrue(fixture.audio.musicFocusLost())
        assertFalse(fixture.audio.musicFocusLost())
        assertFalse(fixture.audio.carriesMusic)
        fixture.packet(byteArrayOf(0, 0))
        assertEquals(listOf(196609, 196614, 196610), fixture.messages.map { it.id })

        fixture.format(AudioRole.MEDIA)
        fixture.packet(byteArrayOf(0, 0))
        assertFalse(fixture.audio.carriesMusic)
        assertTrue(fixture.audio.musicResumed())
        fixture.packet(byteArrayOf(0, 0))
        assertTrue(fixture.audio.carriesMusic)

        fixture.audio.musicFocusLost()
        fixture.format(AudioRole.ALERT)
        fixture.format(AudioRole.MEDIA)
        fixture.packet(byteArrayOf(0, 0))
        assertTrue(fixture.audio.carriesMusic)
    }

    @Test fun microphonePreservesPartialFramesAndSampleTimestamps() {
        val origin = Origin("carlife", "test")
        val microphone = CarlifeMicrophone(MicRequest(7, AudioCodec.PCM_S16LE, 16_000, 1, 20), origin)
        val pcm = ByteArray(1_280) { it.toByte() }
        val events = mutableListOf<ControlEvent.MicPacket>()
        microphone.append(pcm.copyOfRange(0, 512)) { events += it }
        assertTrue(events.isEmpty())
        microphone.append(pcm.copyOfRange(512, pcm.size)) { events += it }
        assertEquals(listOf(0L, 20_000L), events.map { it.ptsUs })
        assertTrue(events.all { it.stream == 7 && it.origin == origin })
        assertContentEquals(pcm, events[0].data + events[1].data)
    }

    @Test fun microphoneCarriesFractionalSamplesWhenResamplingToStereo() {
        val request = MicRequest(7, AudioCodec.PCM_S16LE, 44_100, 2, 1)
        val microphone = CarlifeMicrophone(request, Origin("carlife", "test"))
        val events = mutableListOf<ControlEvent.MicPacket>()
        repeat(4) {
            microphone.append(ByteArray(128) { 1 }) { events += it }
        }
        val firstTen = events.take(10)
        assertEquals(List(9) { 44 * 4 } + 45 * 4, firstTen.map { it.data.size })
        assertEquals((0 until 10).map { it * 44L * 1_000_000 / 44_100 }, firstTen.map { it.ptsUs })
        assertTrue(firstTen.all { packet ->
            packet.data.asList().chunked(4).all { it[0] == it[2] && it[1] == it[3] }
        })
    }
}
