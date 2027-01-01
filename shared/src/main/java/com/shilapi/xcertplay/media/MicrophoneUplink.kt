package com.shilapi.xcertplay.media

import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.compat.recorderRouteTypeCompat
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import com.shilapi.xcertplay.transport.DatagramNetwork
import com.shilapi.xcertplay.transport.DatagramTransport
import com.shilapi.xcertplay.transport.KernelDatagramNetwork
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import com.shilapi.xcertplay.compat.WorkerThreads

/**
 * Captures one PCM microphone stream and sends it back to the phone as sealed CarPlay RTP.
 *
 * The recorder runs only while the matching audio stream is active, so callers start this after
 * the first downlink audio packet and close it on stream teardown.
 */
internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val onDiagnostic: (String) -> Unit = {},
    /**
     * Injected so a test can describe a head unit whose only encoder is the bundled one, or whose
     * encoders all fail. Defaults to the real chain: MediaCodec, then libopus, then Concentus.
     */
    private val opusEncoderFactory: (Int) -> MicrophoneOpusEncoder? = { bitrate ->
        MicrophoneOpusEncoders.create(
            bitrate = bitrate,
            software = { value ->
                SoftwareOpusEncoder(value, onError = { message, error -> Log.w(TAG, message, error) })
            },
        )
    },
    /** The uplink endpoint comes from here so the wired path can run on a userspace stack. */
    private val network: DatagramNetwork = KernelDatagramNetwork,
    /**
     * 「麦克风输入源」设置（[MicrophoneSources]）：0 = 自动。非 0 时排在该音源第一位再走自动候选，
     * 之后仍接上原来的回退阶梯，打不开就继续往下试。
     */
    private val preferredSource: Int = MicrophoneSources.AUTO,
    /** 「麦克风增益」设置（[MicrophoneGain]）：80–200%，默认 100%。 */
    private val gainPercent: Int = MicrophoneGain.DEFAULT_PERCENT,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val stats = MicrophoneCaptureStats(config, report = { message ->
        Log.i(TAG, message)
        onDiagnostic(message)
    })
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramTransport? = null
    @Volatile private var opusEncoder: MicrophoneOpusEncoder? = null
    @Volatile private var effects: List<AudioEffect> = emptyList()
    private var thread: Thread? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val channelMask = if (config.channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "microphone unavailable rate=${config.sampleRate} channels=${config.channels}")
            stats.failure(MicrophoneFailureStage.MIN_BUFFER, code = minBuffer)
            running.set(false)
            return false
        }

        val source = when (config.audioType) {
            "telephony" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            "speechrecognition" -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            else -> MediaRecorder.AudioSource.MIC
        }
        val nextEncoder = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoderFactory(config.bitrate ?: 48_000)
        } else {
            null
        }
        if (config.codec == AudioCodecKind.OPUS && nextEncoder == null) {
            Log.w(TAG, "microphone Opus encoder is unavailable")
            stats.failure(MicrophoneFailureStage.ENCODER)
            running.set(false)
            return false
        }
        if (nextEncoder != null) {
            // Named in the report because the CS11 has no MediaCodec Opus encoder: whether the
            // uplink runs on libopus or on the vendored Java encoder decides how much CPU the
            // 50 packets per second cost, and that cannot be seen from the car without this line.
            val message = "Microphone: encoder type=${config.audioType} codec=OPUS " +
                "implementation=${nextEncoder.implementation}"
            Log.i(TAG, message)
            // A failing report callback must not cost the car its microphone.
            runCatching { onDiagnostic(message) }
        }
        val bufferSize = maxOf(minBuffer * 2, config.frameBytes * 4)
        // 对齐 EasyPlay（MicrophoneUplink.createRecorder）：不做试读探测——CS11 的 HAL 第一次 read 常返回
        // ERROR_INVALID_OPERATION(-3)，但 AudioRecord 本身可用；改为看构造/状态/startRecording 后的
        // recordingState。真正读失败由 capture() 的重试恢复处理。
        var chosen: AudioRecord? = null
        var chosenSource = 0
        Log.i(
            TAG,
            "microphone tuning preferredSource=${MicrophoneSources.sanitize(preferredSource)} " +
                "gain=${MicrophoneGain.sanitize(gainPercent)}% audioType=${config.audioType}",
        )
        for (candidate in sourceCandidates(source)) {
            val candidateRecorder = try {
                // CS11: 4.4 走 legacy 构造
                @Suppress("DEPRECATION")
                AudioRecord(candidate, config.sampleRate, channelMask,
                    AndroidAudioFormat.ENCODING_PCM_16BIT, bufferSize)
            } catch (error: Exception) {
                Log.e(TAG, "microphone recorder creation failed source=$candidate", error)
                continue
            }
            if (candidateRecorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "microphone recorder not initialized source=$candidate state=${candidateRecorder.state}")
                candidateRecorder.release()
                continue
            }
            val started = try {
                candidateRecorder.startRecording()
                candidateRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
            } catch (error: Exception) {
                Log.e(TAG, "microphone startRecording failed source=$candidate", error)
                false
            }
            Log.i(TAG, "microphone candidate source=$candidate rate=${config.sampleRate} recording=$started")
            if (started) {
                chosen = candidateRecorder
                chosenSource = candidate
                break
            }
            runCatching { candidateRecorder.stop() }
            candidateRecorder.release()
        }
        val nextRecorder = chosen
        if (nextRecorder != null) {
            runCatching {
                onDiagnostic("Microphone: source chosen=$chosenSource audioType=${config.audioType} " +
                    "preferred=${MicrophoneSources.sanitize(preferredSource)} gain=${MicrophoneGain.sanitize(gainPercent)}% codec=${config.codec}")
            }
        }
        if (nextRecorder == null) {
            Log.w(TAG, "microphone unavailable on every source rate=${config.sampleRate}")
            stats.failure(MicrophoneFailureStage.RECORDER_INITIALIZATION)
            nextEncoder?.close()
            running.set(false)
            return false
        }

        // 无线链路按 EasyPlay 绑通配地址（bind(null)），避免会话地址还没发布时麦克风 socket 建不起来；
        // 有线用户态 lwIP 仍按会话地址绑定。
        val bindAddress = if (network === com.shilapi.xcertplay.transport.KernelDatagramNetwork) {
            java.net.InetAddress.getByName("0.0.0.0")
        } else {
            serverBindAddress()
        }
        val nextSocket = try {
            network.open(bindAddress)
        } catch (error: Exception) {
            // The address and the cause, not just the exception: measured on 2026-10-13 the wired mic
            // reported `stage=SOCKET_CREATION error=SocketException` and nothing else, while Siri's own
            // input worked -- so the failing value is the whole diagnosis. serverBindAddress() falls back
            // to this ROM's rejected all-zero wildcard when no session address is published, and that is
            // indistinguishable from a lwIP socket-table failure without seeing the address.
            Log.e(
                TAG,
                "microphone socket creation failed address=$bindAddress " +
                    "cause=${error.cause?.javaClass?.name}:${error.cause?.message}",
                error,
            )
            stats.failure(MicrophoneFailureStage.SOCKET_CREATION, error)
            nextRecorder.release()
            nextEncoder?.close()
            running.set(false)
            return false
        }

        recorder = nextRecorder
        socket = nextSocket
        opusEncoder = nextEncoder
        return try {
            // CS11: with the voice effects chain attached the telephony capture returns near-silence
            // (microphone level peak ~5 while the caller hears nothing). EasyPlay never enables software
            // AEC/NS on its call input either, so on the CS11 the chain is off by default;
            // `debug.diplay.mic_effects 1` turns it back on for an on-car comparison.
            if (config.audioType == "telephony" && debugSwitch("debug.diplay.mic_effects", !MicrophoneSources.isCs11Device())) {
                effects = voiceEffects(nextRecorder.audioSessionId)
            }
            // startRecording() 已在候选循环里调用并确认 recordingState=RECORDING。
            stats.started(routeType(nextRecorder))
            thread = WorkerThreads.create({ capture(nextRecorder, nextSocket) }, "carplay-mic").apply {
                isDaemon = true
                start()
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed", error)
            stats.failure(MicrophoneFailureStage.RECORDING, error)
            release()
            false
        }
    }

    /**
     * The sources to try, in order: the user's chosen source (when not automatic), then this app's
     * existing ladder unchanged — so Automatic keeps exactly the order measured on the car — and
     * finally the reference's automatic candidates (EasyPlay `LegacyMicrophoneSources.candidates`)
     * as extra fallbacks. Every candidate is still probed before it is kept, so an unusable
     * preference falls through to the next one.
     */
    private fun sourceCandidates(primary: Int): List<Int> {
        val preferred = MicrophoneSources.sanitize(preferredSource)
        val chosen = if (preferred == MicrophoneSources.AUTO) emptyList() else listOf(preferred)
        // CS11：严格按 EasyPlay 的自动候选顺序——车机上已验证的是 MIC 音源，先试它再回退到本机阶梯；
        // 其它设备保持原顺序（主音源优先，自动候选兜底）。
        return if (MicrophoneSources.isCs11Device()) {
            (chosen + MicrophoneSources.automatic() + sourceLadder(primary)).distinct()
        } else {
            (chosen + sourceLadder(primary) + MicrophoneSources.automatic()).distinct()
        }
    }

    private fun sourceLadder(primary: Int): List<Int> = listOf(
        primary,
        // The CS11 only opens the microphone through VOICE_COMMUNICATION: VOICE_RECOGNITION, MIC and
        // DEFAULT all answer the probe with -3 there, which is why Siri (speechrecognition) fell back
        // to the iPhone's own microphone while a call — which already uses VOICE_COMMUNICATION — sent
        // the car's microphone fine.
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.DEFAULT,
    ).distinct()

    private fun voiceEffects(sessionId: Int): List<AudioEffect> = listOfNotNull(
        enabledEffect("AEC") {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null
        },
        enabledEffect("NS") {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
        },
    )

    // Advertised effects may still fail to initialize on a vendor ROM. Keep recording without them.
    private fun enabledEffect(name: String, create: () -> AudioEffect?): AudioEffect? {
        var effect: AudioEffect? = null
        try {
            effect = create()
            if (effect != null) {
                val status = effect.setEnabled(true)
                if (status == AudioEffect.SUCCESS && effect.enabled) {
                    Log.i(TAG, "microphone effect=$name enabled=true")
                    return effect
                }
                Log.w(TAG, "microphone effect=$name could not be enabled status=$status")
            } else {
                Log.i(TAG, "microphone effect=$name unavailable")
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "microphone effect=$name unavailable; continuing without it", error)
        }
        effect?.let(::releaseEffect)
        return null
    }

    private fun releaseEffect(effect: AudioEffect) {
        try {
            effect.release()
        } catch (error: RuntimeException) {
            Log.w(TAG, "microphone effect release failed", error)
        }
    }

    private fun capture(recorder: AudioRecord, socket: DatagramTransport) {
        val frame = ByteArray(config.frameBytes)
        val readBuffer = ByteArray(maxOf(frame.size, MIN_READ_BYTES))
        val counters = MicrophoneCounters()
        val routeInfo = { routeType(recorder) }
        var filled = 0
        var levelPeak = 0
        var levelFrames = 0
        var readRecoveries = 0
        try {
            while (running.get()) {
                stats.reading()
                // CS11: 4.4 的 3 参 read 即阻塞
                val count = recorder.read(readBuffer, 0, readBuffer.size)
                stats.read(count)
                if (count < 0) {
                    if (!running.get()) return
                    Log.e(TAG, "microphone read failed code=$count")
                    // EasyPlay MicrophoneReadRecovery：-3 等可恢复错误先 stop → 等 50ms → 重新 startRecording，
                    // 最多 3 次；-6（DEAD_OBJECT）不重试。
                    if (readRecoveries < 3 && count != -6) {
                        readRecoveries++
                        runCatching { recorder.stop() }
                        try { Thread.sleep(50) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
                        val restarted = runCatching {
                            recorder.startRecording()
                            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        }.getOrDefault(false)
                        Log.i(TAG, "microphone read recovery attempt=$readRecoveries code=$count restarted=$restarted")
                        runCatching { onDiagnostic("Microphone: read recovery attempt=$readRecoveries code=$count restarted=$restarted") }
                        if (restarted) continue
                    }
                    stats.failure(MicrophoneFailureStage.READ, code = count)
                    return
                }
                readRecoveries = 0
                if (count == 0) {
                    stats.flush(routeType = routeInfo)
                    continue
                }
                var offset = 0
                while (offset < count && running.get()) {
                    val copied = minOf(frame.size - filled, count - offset)
                    readBuffer.copyInto(frame, filled, offset, offset + copied)
                    filled += copied
                    offset += copied
                    if (filled == frame.size) {
                        // 增益在编码之前作用在 PCM 上（EasyPlay 的麦克风增益设置）；返回值兼作电平峰值。
                        val peak = MicrophoneGain.applyPcm16InPlace(frame, frame.size, gainPercent)
                        sendFrame(socket, counters, frame)
                        // A silent capture (routing or effect chain) otherwise looks identical to a
                        // working one in the byte counters, so report the level once per second.
                        levelPeak = maxOf(levelPeak, peak)
                        if (++levelFrames >= LEVEL_FRAMES_PER_LOG) {
                            Log.i(TAG, "microphone level peak=$levelPeak frames=$levelFrames")
                            levelPeak = 0
                            levelFrames = 0
                        }
                        filled = 0
                    }
                }
                stats.flush(routeType = routeInfo)
            }
        } catch (error: Exception) {
            if (running.get()) {
                Log.e(TAG, "microphone capture failed", error)
                stats.failure(MicrophoneFailureStage.CAPTURE, error)
            }
        } finally {
            stats.flush(ended = true, routeType = routeInfo)
            running.set(false)
            release()
        }
    }

    private fun sendFrame(socket: DatagramTransport, counters: MicrophoneCounters, frame: ByteArray) {
        val bodies = if (config.codec == AudioCodecKind.OPUS) {
            opusEncoder?.encode(frame).orEmpty()
        } else {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        }
        stats.encoded(bodies.size, if (bodies.isEmpty()) 1 else bodies.count { it.isEmpty() })
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.rtpSamplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramTransport,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        )
        try {
            socket.send(packet, packet.size, config.host, config.port)
            stats.sent()
        } catch (error: Exception) {
            stats.sendFailed()
            if (running.get()) throw error
        }
    }

    private fun routeType(recorder: AudioRecord): Int? = runCatching { recorderRouteTypeCompat(recorder) }.getOrNull()

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Best effort; release below is authoritative.
        }
        try {
            socket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        thread?.let { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        release()
    }

    @Synchronized
    private fun release() {
        running.set(false)
        val currentEffects = effects
        effects = emptyList()
        currentEffects.forEach(::releaseEffect)
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
            // Best effort.
        }
        val currentEncoder = opusEncoder
        opusEncoder = null
        currentEncoder?.close()
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MIN_READ_BYTES = 2_048
        /** 20 ms frames per level report (one second at 48 kHz). */
        const val LEVEL_FRAMES_PER_LOG = 50
        const val CLOSE_JOIN_MILLIS = 500L
    }
}
