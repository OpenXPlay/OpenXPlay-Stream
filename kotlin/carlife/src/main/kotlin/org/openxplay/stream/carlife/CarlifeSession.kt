// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-02

package org.openxplay.stream.carlife

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.openxplay.stream.core.*

/** One head unit and one authenticated lifetime; a reconnect always receives a new instance. */
internal class CarlifeSession(
    val peer: String,
    private val config: CarlifeConfig,
    private val info: CarlifeDeviceInfo,
    private val host: OutputHost,
    private val origin: Origin,
    private val status: (CarlifeStatus) -> Unit,
    private val diagnosticSink: (String) -> Unit,
    private val sourceFormat: () -> VideoFormat? = { null },
    private val mediaCounters: () -> String = { "" },
    private val wakeAudio: () -> Unit = {},
    private val microphoneCurrent: (MicRequest) -> Boolean = { true },
    private val finishAudio: ((finish: () -> Unit, abort: () -> Unit) -> Unit)? = null,
    private val clock: () -> Long = System::nanoTime,
) {
    private companion object {
        val quietRxIds = setOf(131074, 425985, 425998, 360449)
        val quietTxIds = setOf(131073, 131074) + CarlifeAudio.Lane.entries.map { it.dataId }
        const val KEYFRAME_RECOVERY_INTERVAL_NS = 1_000_000_000L
        const val KEYFRAME_REFRESH_INTERVAL_NS = 5_000_000_000L
        /**
         * Newer receivers (CarLife 4.3) send no challenge and wait for the sender's 65611, the path where the
         * sender checks the head unit after its statistics (Baidu integration guide §17.2). Older receivers
         * challenge right after device info, so the result goes out unasked only after this wait.
         */
        const val UNSOLICITED_AUTH_RESULT_AFTER_NS = 3_000_000_000L
    }

    val active = AtomicBoolean(true)
    private val channels = ConcurrentHashMap<Int, CarlifeConnection>()
    private val crypto = CarlifeCrypto()
    private var version = false
    private var peerMajor = 0L
    private var profile: ReceiverProfile? = null
    private var deviceSent = false
    private var authAnswered = false
    private var authAccepted = false
    private var deviceSentAt: Long? = null
    @Volatile var authenticated = false
        private set
    @Volatile var streaming = false
        private set
    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set
    @Volatile var fps = config.fps
        private set
    /** The selected receiver generation; available after 98305. */
    internal val receiver: ReceiverProfile get() = checkNotNull(profile)
    internal val parameterSetsInEveryKeyframe: Boolean get() = receiver.parameterSetsInEveryKeyframe
    private var encoderChannel = 1
    private var encryptionRequested = false
    // Recovery requests are coalesced and the periodic refresh follows keyframes actually sent, so a
    // queue overflow cannot feed a loop of keyframe requests and large IDR writes.
    private val keyframeLock = Any()
    private var lastKeyframeRequest: Long? = null
    private var lastKeyframeSent: Long? = null
    private var pendingKeyframeReason: String? = null
    private val keyframeRequestsDeferred = AtomicLong()
    private var queueOverflowLogged = false
    private val lastSent = AtomicLong(System.nanoTime())
    private val sent = AtomicLong()
    private val createdAt = System.nanoTime()
    @Volatile private var phase = "awaiting_version"
    private val lastReceived = AtomicLong(createdAt)
    private val received = AtomicLong()
    private val keyframeRequests = AtomicLong()
    private val inputDown = AtomicLong()
    private val inputUp = AtomicLong()
    private val inputMove = AtomicLong()
    private var previousTouchCount = 0
    private var activeContacts: List<TouchContact> = emptyList()
    private var lastSummary = createdAt
    private var knownFormat: VideoFormat? = null
    private data class VideoNegotiation(val requestedSize: Viewport, val frameSize: Viewport)
    private var videoNegotiation: VideoNegotiation? = null
    @Volatile var audio: CarlifeAudio? = null
        private set
    val carriesAudio: Boolean get() = connected(3)
    private data class Capture(val framer: CarlifeMicrophone, val startedAt: Long) {
        @Volatile var sawPcm = false
        var warned = false
    }
    @Volatile private var capture: Capture? = null
    private var microphoneConnection: CarlifeConnection? = null
    private var microphoneRequest: MicRequest? = null
    private val audioConnections = mutableMapOf<Int, CarlifeConnection>()
    private data class Failure(val channel: Int, val id: Int?, val cause: String)
    private val rootFailure = AtomicReference<Failure?>()
    private val wireLogAt = mutableMapOf<Int, Long>()

    private fun diagnostic(event: String) {
        diagnosticSink("session=${origin.clientId} phase=$phase elapsedMs=${(System.nanoTime() - createdAt) / 1_000_000} $event")
    }

    private fun diagnosticVersion(value: Long?): String = when (value) {
        null -> "absent"
        in 0L..999L -> value.toString()
        else -> "out_of_range"
    }

    private fun stage(next: String) {
        phase = next
        diagnostic("phase_changed")
    }

    fun attach(connection: CarlifeConnection) {
        if (!active.get()) { connection.close(); return }
        if (connection.usb) {
            channels.values.toSet().forEach { it.close() }
            channels.clear()
            for (channel in 1..7) channels[channel] = connection
        } else channels.put(connection.channel, connection)?.close()
        diagnostic("transport_opened peer=$peer channel=${connection.channel} transport=${if (connection.usb) "usb" else "tcp"}")
        if (connection.usb || connection.channel in 3..5) {
            if (connection.usb || connection.channel == 3 || connection.channel == 5) {
                publishCapabilities()
            }
            wakeAudio()
        }
    }

    fun owns(connection: CarlifeConnection): Boolean = channels[connection.channel] === connection

    fun ownsChannel(channel: Int): Boolean = channels[channel] != null

    private fun connected(channel: Int): Boolean = channels[channel]?.active?.get() == true

    fun receive(wire: CarlifeMessage) {
        if (!active.get()) return
        val message = crypto.transform(wire, false)
        lastReceived.set(System.nanoTime())
        received.incrementAndGet()
        if (message.id !in quietRxIds) {
            val now = System.nanoTime()
            val previous = wireLogAt[message.id]
            if ((previous != null && now - previous >= 10_000_000_000L) || (previous == null && wireLogAt.size < 64)) {
                wireLogAt[message.id] = now
                diagnostic("rx channel=${message.channel} id=${message.id} bytes=${message.payload.size}")
            }
        }
        if (message.id == 360449 && message.channel == 5) {
            receiveMicrophone(message.payload)
            return
        }
        if (!version && message.id != 98305) return
        val payload by lazy { Proto.parse(message.payload) }
        when (message.id) {
            98305 -> {
                protocolRequire(!version, "unexpected_phase")
                val announced = payload.number(1) ?: run {
                    diagnostic("version_rejected major=absent minor=${diagnosticVersion(payload.number(2))}")
                    throw CarlifeProtocolException("version_mismatch")
                }
                val selected = ReceiverProfile.of(announced) ?: run {
                    diagnostic("version_rejected major=${diagnosticVersion(announced)} minor=${diagnosticVersion(payload.number(2))}")
                    throw CarlifeProtocolException("version_mismatch")
                }
                peerMajor = announced
                profile = selected
                version = true
                stage("version_matched")
                send(1, 65538, ProtoWriter().number(1, 1).number(2, announced).build())
                report(CarlifeState.CONNECTED)
            }
            98343, 98307 -> sendDevice()
            98376 -> {
                protocolRequire(deviceSent, "unexpected_phase")
                val answer = CarlifeCrypto.authenticate(info, payload.text(1) ?: throw CarlifeProtocolException("malformed_protobuf"))
                send(1, 65609, ProtoWriter().text(1, answer).build())
                authAnswered = true
                stage("auth_answered")
            }
            98378 -> {
                protocolRequire(authAnswered, "unexpected_phase")
                protocolRequire(payload.number(1) == 1L, "auth_rejected")
                authAccepted = true
                stage("auth_accepted")
                send(1, 65611, ProtoWriter().number(1, 1).build())
            }
            98380 -> {
                protocolRequire(authAccepted, "unexpected_phase")
                // A late challenge after an unasked result is answered as usual, so its acknowledgement can repeat.
                if (authenticated) {
                    diagnostic("auth acknowledged repeated=true peerMajor=$peerMajor")
                    return
                }
                authenticated = true
                stage("established")
                report(CarlifeState.AUTHENTICATED)
                val flags = listOf("AAC_SUPPORT" to 0, "CONTENT_ENCRYPTION" to 0,
                    "CONNECT_TYPE" to if (channels[1]?.usb == true) 2 else 5)
                val writer = ProtoWriter().number(1, flags.size.toLong())
                for ((key, value) in flags) writer.data(2, ProtoWriter().text(1, key).number(2, value.toLong()).build())
                if (send(1, 65617, writer.build())) establishAudio()
            }
            98386 -> {
                if (payload.messages(2).any { it.text(1) == "CONTENT_ENCRYPTION" && it.number(2) == 1L } &&
                    !encryptionRequested && !crypto.active) {
                    encryptionRequested = true
                    diagnostic("encryption requested=true active=false")
                    send(1, 65642)
                }
            }
            98411 -> {
                protocolRequire(authenticated && !crypto.active, "unexpected_phase")
                val key = crypto.negotiate(payload.text(1) ?: throw CarlifeProtocolException("malformed_protobuf"))
                send(1, 65644, ProtoWriter().text(1, key).build())
            }
            98413 -> { protocolRequire(!crypto.active, "unexpected_phase"); send(1, 65646) }
            98415 -> { crypto.activate(); diagnostic("encryption active=true") }
            98311 -> {
                // A receiver that does not challenge the sender establishes the session at video
                // negotiation, as a 4.x receiver does at 98380.
                if (!authenticated && !receiver.challenges) {
                    authenticated = true
                    stage("established")
                    diagnostic("authentication absent peerMajor=$peerMajor")
                    report(CarlifeState.AUTHENTICATED)
                }
                protocolRequire(authenticated, "unexpected_phase")
                val rawWidth = payload.number(1)
                val rawHeight = payload.number(2)
                protocolRequire(rawWidth in 16L..16384L && rawHeight in 16L..16384L, "invalid_display")
                val requestedWidth = rawWidth!!.toInt()
                val requestedHeight = rawHeight!!.toInt()
                val scale = minOf(1.0, config.maxWidth.toDouble() / requestedWidth,
                    config.maxHeight.toDouble() / requestedHeight)
                val fittedFrame = Viewport(
                    ((requestedWidth * scale).toInt() / 2 * 2).coerceAtLeast(16),
                    ((requestedHeight * scale).toInt() / 2 * 2).coerceAtLeast(16),
                )
                val source = sourceFormat()?.takeIf { it.codec == VideoCodec.H264 && supportsSourceSize(it) }
                width = source?.width ?: fittedFrame.width
                height = source?.height ?: fittedFrame.height
                val requestedFps = payload.number(3)?.toInt() ?: 0
                fps = if (requestedFps > 0) requestedFps.coerceIn(1, config.fps) else config.fps
                encoderChannel = message.channel
                val sizeSource = if (source == null) "headunit_request" else "existing_h264_source"
                diagnostic("video_negotiated requested=${requestedWidth}x$requestedHeight selected=${width}x$height fps=$fps codec=H264 " +
                    "sizeSource=$sizeSource frameSize=${fittedFrame.width}x${fittedFrame.height}")
                stage("video_negotiated")
                // The relay uses the fitted head-unit request as its target picture size.
                videoNegotiation = VideoNegotiation(Viewport(requestedWidth, requestedHeight), fittedFrame)
                publishCapabilities()
                if (encoderInfo()) establishAudio()
                report(CarlifeState.AUTHENTICATED)
            }
            98313 -> {
                protocolRequire(authenticated && width > 0, "unexpected_phase")
                streaming = true
                stage("video_requested")
                sendKeyframeRequest("peer_start")
            }
            98389 -> runCatching { Proto.parse(message.payload).text(1) }.getOrNull()
                ?.let { diagnostic("peer_code code=$it") }
            98314 -> {
                streaming = false
                stage("video_stopped")
                releaseTouches()
                report(CarlifeState.AUTHENTICATED)
            }
            425985, 425998 -> if (authenticated && width > 0) {
                runCatching {
                    val touch = CarlifeInput.touch(message.payload, message.id == 425998, width, height, origin, activeContacts)
                    val count = touch.contacts.count { it.pressed }
                    when {
                        count > previousTouchCount -> { inputDown.incrementAndGet(); diagnostic("input_down contacts=$count points=${points(touch.contacts)}") }
                        count < previousTouchCount -> { inputUp.incrementAndGet(); diagnostic("input_up contacts=$count points=${points(touch.contacts)}") }
                        else -> inputMove.incrementAndGet()
                    }
                    previousTouchCount = count
                    activeContacts = touch.contacts.filter { it.pressed }
                    host.control(touch)
                }.onFailure { diagnostic("input_ignored id=${message.id} cause=invalid_touch") }
            }
            98344 -> {
                val moduleStatus = runCatching { payload }.getOrNull()
                val module = moduleStatus?.number(1)
                val status = moduleStatus?.number(2)
                diagnostic("headunit_module module=${module ?: "none"} status=${status ?: "none"}")
                if (authenticated && module == 3L && status != null) {
                    if (status == 0L) {
                        if (carriesAudio && audio?.musicFocusLost() == true) {
                            wakeAudio()
                            forwardKey(KeyCode.PLAY_PAUSE)
                        }
                    } else audio?.musicResumed()
                }
            }
            425992 -> if (authenticated) {
                val code = runCatching { payload.number(1)?.toInt() }.getOrNull()
                when (code) {
                    31 -> if (audio?.musicResumed() != false) {
                        wakeAudio()
                        forwardKey(KeyCode.PLAY_PAUSE)
                    }
                    32 -> if (audio?.carriesMusic == true) forwardKey(KeyCode.PLAY_PAUSE)
                    else -> CarlifeInput.key(code)?.let { key ->
                        if (key == KeyCode.PLAY_PAUSE) audio?.musicResumed()
                        forwardKey(key)
                    }
                }
            }
            // Empty keepalives and unknown extension messages are valid traffic, with no mandatory reply.
        }
    }

    private fun forwardKey(key: KeyCode) {
        diagnostic("input_key code=${key.name}")
        host.control(ControlEvent.Key(key, true, origin))
        host.control(ControlEvent.Key(key, false, origin))
    }

    private fun establishAudio() {
        if (!active.get() || audio != null) return
        audio = CarlifeAudio({ channel, id, bytes -> sendAudio(channel, id, bytes) }, diagnostic = ::diagnostic)
        wakeAudio()
    }

    private fun sendAudio(channel: Int, id: Int, bytes: ByteArray = byteArrayOf(), closing: Boolean = false): Boolean =
        runCatching {
            val connection = if (channel in 3..5) audioConnections[channel] else channels[channel]
            connection != null && sendOn(connection, channel, id, bytes, closing)
        }.getOrElse {
            diagnostic("audio_write_failed channel=$channel id=$id error=${it.javaClass.simpleName}")
            false
        }

    /** A replacement socket needs a fresh lane init even when the source format has not changed. */
    fun refreshAudioChannels() {
        val audio = audio ?: return
        for (lane in CarlifeAudio.Lane.entries) {
            val wire = channels[lane.channel] ?: continue
            val previous = audioConnections.put(lane.channel, wire)
            if (previous != null && wire !== previous) audio.channelReplaced(lane)
        }
    }

    /** Called by the audio worker. The protocol reader owns the published framer's conversion state. */
    fun setMicrophone(request: MicRequest?) {
        if (audio == null || !active.get()) return
        val wire = channels[5]?.takeIf { it.active.get() }
        if (wire !== microphoneConnection) {
            microphoneConnection = wire
            microphoneRequest = null
            capture = null
        }
        if (request === microphoneRequest || wire == null) return
        microphoneRequest = request
        val previous = capture
        if (request == null) {
            capture = null
            if (previous != null) microphoneControl(65571)
        } else {
            // Publish before starting capture so the first PCM can be handled as soon as it arrives.
            val next = Capture(CarlifeMicrophone(request, origin), System.nanoTime())
            capture = next
            if (previous == null && !microphoneControl(65572)) capture = null
        }
    }

    private fun microphoneControl(id: Int, closing: Boolean = false): Boolean {
        val sent = sendAudio(1, id, closing = closing)
        diagnostic("audio_mic_control id=$id outcome=${if (sent) "sent" else "failed"}")
        return sent
    }

    private fun receiveMicrophone(pcm: ByteArray) {
        val current = capture ?: return
        if (!microphoneCurrent(current.framer.request) || pcm.isEmpty() || pcm.size % 2 != 0) return
        if (!current.sawPcm) {
            current.sawPcm = true
            diagnostic("audio_mic_first_pcm stream=${current.framer.request.stream} " +
                "afterStartMs=${(System.nanoTime() - current.startedAt) / 1_000_000} bytes=${pcm.size}")
        }
        current.framer.append(pcm) {
            if (capture === current && active.get() && microphoneCurrent(current.framer.request)) host.control(it)
        }
    }

    private fun sendDevice() {
        if (deviceSent) return
        send(1, 65540, ProtoWriter().text(1, "Android").text(4, info.brand).text(14, info.model)
            .text(20, info.sdk).text(24, "4.0.0").build())
        deviceSent = true
        deviceSentAt = clock()
        stage("device_sent")
    }

    private fun publishCapabilities() {
        val (requestedSize, frameSize) = videoNegotiation ?: return
        host.capabilities(OutputCapabilities(LatencyClass.INTERACTIVE,
            listOf(DecoderSupport("avc1.64002a", true), DecoderSupport("avc1.42e01f", true)),
            mapOf(ScreenId.MAIN to DisplayInfo(requestedSize.width, requestedSize.height, 160, fps.toDouble(),
                frameSize = frameSize)), touch = 10, keys = KeyCode.entries.toSet(),
            audio = if (carriesAudio) setOf(AudioCodec.PCM_S16LE) else emptySet(),
            microphone = carriesAudio && connected(5), prefersH264 = true))
    }

    private fun supportsSourceSize(format: VideoFormat): Boolean =
        maxOf(format.width, format.height) <= 1920 && minOf(format.width, format.height) <= 1080

    fun format(format: VideoFormat) {
        if (!authenticated || width == 0) return
        protocolRequire(format.codec == VideoCodec.H264, "unsupported_source_codec")
        protocolRequire(supportsSourceSize(format), "unsupported_source_size")
        if (knownFormat !== format) {
            knownFormat = format
            diagnostic("video_source codec=${format.codec} size=${format.width}x${format.height} fpsHint=${format.fpsHint ?: 0.0}")
        }
        if (width != format.width || height != format.height) {
            width = format.width
            height = format.height
            streaming = false
            stage("video_reconfiguring")
            encoderInfo()
            sendKeyframeRequest("source_size_change")
        }
    }

    private fun encoderInfo(): Boolean =
        send(encoderChannel, 65544, ProtoWriter().number(1, width.toLong()).number(2, height.toLong())
            .number(3, fps.toLong()).build())

    fun video(payload: ByteArray): Boolean {
        if (!active.get() || !authenticated || !streaming) return false
        if (!send(2, 131073, payload)) return false
        if (sent.incrementAndGet() == 1L) {
            stage("streaming")
            report(CarlifeState.STREAMING)
        }
        return true
    }

    fun tick() {
        if (!version || !active.get()) return
        if (System.nanoTime() - lastSent.get() > 1_000_000_000L) {
            send(if (channels[2] != null) 2 else 1, 131074)
        }
        val sentAt = deviceSentAt
        if (sentAt != null && receiver.challenges && !authenticated && !authAnswered && !authAccepted) {
            val waited = clock() - sentAt
            if (waited >= UNSOLICITED_AUTH_RESULT_AFTER_NS) {
                authAccepted = true
                diagnostic("auth unsolicited_result=true reason=no_challenge_after_device_info peerMajor=$peerMajor " +
                    "waitedMs=${waited / 1_000_000}")
                send(1, 65611, ProtoWriter().number(1, 1).build())
            }
        }
        if (streaming) {
            flushKeyframeRequest()
            val time = clock()
            val refresh = synchronized(keyframeLock) {
                lastKeyframeSent.let { it == null || time - it >= KEYFRAME_REFRESH_INTERVAL_NS } &&
                    lastKeyframeRequest.let { it == null || time - it >= KEYFRAME_REFRESH_INTERVAL_NS }
            }
            if (refresh) sendKeyframeRequest("periodic")
            if (sent.get() > 0) report(CarlifeState.STREAMING)
        }
        val now = System.nanoTime()
        capture?.let {
            if (!it.sawPcm && !it.warned && now - it.startedAt >= 2_000_000_000L) {
                it.warned = true
                diagnostic("audio_mic_silent stream=${it.framer.request.stream} msSinceStart=${(now - it.startedAt) / 1_000_000}")
            }
        }
        if (now - lastSummary >= 10_000_000_000L) {
            lastSummary = now
            diagnostic("summary rx=${received.get()} sent=${sent.get()} keyframeRequests=${keyframeRequests.get()} " +
                "keyframeRequestsDeferred=${keyframeRequestsDeferred.get()} " +
                "inputDown=${inputDown.get()} inputUp=${inputUp.get()} inputMove=${inputMove.get()} " +
                "lastRxMs=${(now - lastReceived.get()) / 1_000_000} lastTxMs=${(now - lastSent.get()) / 1_000_000} " +
                "encryption=${crypto.active} ${mediaCounters()} ${audio?.stats.orEmpty()}")
        }
    }

    /** Asks the source for a keyframe at most once per second; later reasons wait for the pending one. */
    fun requestKeyframeRecovery(reason: String) {
        synchronized(keyframeLock) {
            if (pendingKeyframeReason == null) pendingKeyframeReason = reason
            else keyframeRequestsDeferred.incrementAndGet()
        }
        flushKeyframeRequest()
    }

    /** Sends a deferred recovery request once its interval has passed. Callable from any worker. */
    fun flushKeyframeRequest() {
        val reason = synchronized(keyframeLock) {
            val time = clock()
            val reason = pendingKeyframeReason ?: return
            if (!streaming || lastKeyframeRequest.let { it != null && time - it < KEYFRAME_RECOVERY_INTERVAL_NS }) return
            reason
        }
        sendKeyframeRequest(reason)
    }

    /** A queued keyframe makes any pending recovery request redundant. */
    fun keyframeQueued() = synchronized(keyframeLock) { pendingKeyframeReason = null }

    fun keyframeSent() = synchronized(keyframeLock) { lastKeyframeSent = clock() }

    /** Logs the first overflow of this session; the summary carries the running count. */
    fun queueOverflow(facts: String) {
        val first = synchronized(keyframeLock) { !queueOverflowLogged.also { queueOverflowLogged = true } }
        if (first) diagnostic("video_queue_overflow $facts action=reset_queue")
    }

    private fun sendKeyframeRequest(reason: String) {
        val time = clock()
        val sinceLast = synchronized(keyframeLock) {
            val previous = lastKeyframeRequest
            pendingKeyframeReason = null
            lastKeyframeRequest = time
            previous?.let { ((time - it) / 1_000_000).toString() } ?: "none"
        }
        if (keyframeRequests.incrementAndGet() <= 8) diagnostic("video_keyframe_request reason=$reason sinceLastMs=$sinceLast")
        host.control(ControlEvent.KeyFrameRequest(ScreenId.MAIN, origin))
    }

    private fun send(channel: Int, id: Int, payload: ByteArray = byteArrayOf()): Boolean {
        val connection = channels[channel] ?: return false
        return sendOn(connection, channel, id, payload, closing = false)
    }

    private fun sendOn(connection: CarlifeConnection, channel: Int, id: Int, payload: ByteArray, closing: Boolean): Boolean {
        if (!closing && !active.get()) return false
        val message = crypto.transform(CarlifeMessage(channel, id, payload), true)
        if (!connection.write(message)) return false
        lastSent.set(System.nanoTime())
        if (id !in quietTxIds) diagnostic("tx channel=$channel id=$id bytes=${message.payload.size}")
        return true
    }

    fun report(state: CarlifeState, reason: String? = null) {
        status(CarlifeStatus(state, peer, width, height, fps, sent.get(), reason))
    }

    fun releaseTouches() {
        if (previousTouchCount > 0) { inputUp.incrementAndGet(); previousTouchCount = 0 }
        val released = activeContacts.map { it.copy(pressed = false) }
        activeContacts = emptyList()
        if (released.isNotEmpty()) diagnostic("input_up contacts=0 points=${points(released)} cause=session_release")
        host.control(ControlEvent.Touch(ScreenId.MAIN, released, origin))
    }

    private fun points(contacts: List<TouchContact>): String = contacts.joinToString(";") {
        java.lang.String.format(java.util.Locale.ROOT, "%d:%.4f,%.4f,%s", it.id, it.x, it.y, if (it.pressed) "down" else "up")
    }

    fun transportFailure(now: Long): Pair<Int, String>? {
        channels.values.firstNotNullOfOrNull { it.stalledChannel(now) }?.let { return it to "write_timeout" }
        return if (!authenticated && now - createdAt >= 30_000_000_000L) 1 to "handshake_timeout" else null
    }

    fun close(cause: String = "local_close") {
        if (active.compareAndSet(true, false)) {
            videoNegotiation = null
            val root = rootFailure.get()
            val endedCause = root?.cause ?: cause
            val rootChannel = root?.channel ?: 0
            val affected = channels.keys.sorted().joinToString(",")
            diagnostic("session_closed cause=$endedCause originChannel=$rootChannel affected=$affected sent=${sent.get()} " +
                "${mediaCounters()} ${audio?.stats.orEmpty()}")
            channels.values.toSet().forEach {
                diagnostic("transport_closed peer=$peer channel=${it.channel} transport=${if (it.usb) "usb" else "tcp"} cause=$endedCause originChannel=$rootChannel")
            }
            fun closeTransports() {
                channels.values.toSet().forEach { it.close() }
                channels.clear()
            }
            if (audio != null && finishAudio != null) {
                if (endedCause == "write_timeout") closeTransports()
                finishAudio({
                    try {
                        if (capture != null && connected(5)) microphoneControl(65571, closing = true)
                        capture = null
                        audio?.close { channel, id, bytes -> sendAudio(channel, id, bytes, closing = true) }
                    } finally { closeTransports() }
                }, ::closeTransports)
            } else closeTransports()
            releaseTouches()
            host.capabilities(OutputCapabilities(LatencyClass.INTERACTIVE, emptyList(), emptyMap(), 0,
                emptySet(), emptySet(), false))
        }
    }

    fun failure(channel: Int, id: Int?, cause: String, errorClass: String) {
        if (!active.get()) return
        if (rootFailure.compareAndSet(null, Failure(channel, id, cause))) {
            val transport = if (channels[channel]?.usb == true) "usb" else "tcp"
            diagnostic("error transport=$transport channel=$channel id=${id ?: 0} cause=$cause class=$errorClass " +
                "affected=${channels.keys.sorted().joinToString(",")}")
        }
    }
}
