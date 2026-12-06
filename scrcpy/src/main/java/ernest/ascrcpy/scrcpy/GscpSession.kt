package ernest.ascrcpy.scrcpy

import android.util.Log
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * A mirroring session with the GameScrcpy server (`gs-server`) over GSCP/1.
 *
 * The server is started by [ScrcpyClient] through `app_process`; this class owns the two ADB
 * streams: control (handshake, input, heartbeat) and video (session description, codec config
 * and H.264 access units). The video stream is decoded into the same [Surface] as the other
 * transports.
 */
internal class GscpSession(
    private val adb: AdbClient,
    private val token: ByteArray,
    private val socketName: String,
    private val config: ScrcpyConfig,
    private val surface: Surface,
    private val scope: CoroutineScope,
    private val onVideoSize: (VideoSize) -> Unit,
    private val onFailure: (Throwable) -> Unit,
) {
    private var control: AdbChannel? = null
    private var video: AdbChannel? = null

    private val pipeline = GscpVideoPipeline(surface, onVideoSize)

    @Volatile private var capabilities = 0L

    private val writeMutex = Mutex()
    private var videoJob: Job? = null
    private var controlJob: Job? = null
    private var heartbeatJob: Job? = null
    private var pingNonce = 0
    private var lastKeyframeRequestMillis = 0L

    suspend fun start() {
        val controlChannel = openStream()
        control = controlChannel

        val hello = withTimeout(HANDSHAKE_TIMEOUT_MILLIS) {
            readFrame(controlChannel, GscpProtocol.CONTROL_PAYLOAD_LIMIT)
        }
        if (hello.type != GscpProtocol.SERVER_HELLO) {
            throw IOException("Expected ServerHello, received 0x${hello.type.toString(16)}")
        }
        val nonce = GscpProtocol.parseServerHello(hello.payload)
        write(controlChannel, GscpProtocol.clientHello(token, nonce))

        val welcomeFrame = withTimeout(HANDSHAKE_TIMEOUT_MILLIS) {
            readFrame(controlChannel, GscpProtocol.CONTROL_PAYLOAD_LIMIT)
        }
        if (welcomeFrame.type == GscpProtocol.HANDSHAKE_ERROR) {
            throw IOException(GscpProtocol.parseHandshakeError(welcomeFrame.payload))
        }
        if (welcomeFrame.type != GscpProtocol.WELCOME) {
            throw IOException("Expected Welcome, received 0x${welcomeFrame.type.toString(16)}")
        }
        val welcome = GscpProtocol.parseWelcome(welcomeFrame.payload)
        capabilities = welcome.capabilities
        Log.i(
            TAG,
            "welcome from ${welcome.manufacturer} ${welcome.model} " +
                "(Android ${welcome.androidRelease}, sdk ${welcome.sdkInt}), " +
                "capabilities=0x${welcome.capabilities.toString(16)}",
        )

        val videoChannel = openStream()
        video = videoChannel
        val videoHello = withTimeout(HANDSHAKE_TIMEOUT_MILLIS) {
            readFrame(videoChannel, GscpProtocol.CONTROL_PAYLOAD_LIMIT)
        }
        val videoNonce = GscpProtocol.parseServerHello(videoHello.payload)
        write(videoChannel, GscpProtocol.channelOpen(token, videoNonce, GscpProtocol.CHANNEL_VIDEO))
        val accepted = withTimeout(HANDSHAKE_TIMEOUT_MILLIS) {
            readFrame(videoChannel, GscpProtocol.CONTROL_PAYLOAD_LIMIT)
        }
        if (accepted.type != GscpProtocol.CHANNEL_ACCEPTED) {
            throw IOException("Expected ChannelAccepted, received 0x${accepted.type.toString(16)}")
        }
        if (GscpProtocol.parseChannelAccepted(accepted.payload) != GscpProtocol.CHANNEL_VIDEO) {
            throw IOException("gs-server accepted the wrong channel")
        }

        write(controlChannel, GscpProtocol.configureVideo(config))

        videoJob = scope.launch { runVideo(videoChannel) }
        controlJob = scope.launch { runControl(controlChannel) }
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MILLIS)
                runCatching { send(GscpProtocol.ping(pingNonce++, System.nanoTime() / 1_000)) }
            }
        }
    }

    suspend fun injectTouch(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        pressure: Float,
        screenSize: VideoSize,
    ) {
        if (capabilities and GscpProtocol.CAPABILITY_INPUT == 0L) return
        val session = pipeline.session
        if (session == 0) return
        // MotionEvent: DOWN=0, UP=1, MOVE=2, CANCEL=3, POINTER_DOWN=5, POINTER_UP=6.
        val touchAction = when (action) {
            5 -> 0
            6 -> 1
            0, 1, 2, 3 -> action
            else -> return
        }
        val normalizedX = normalize(x, screenSize.width)
        val normalizedY = normalize(y, screenSize.height)
        val fixedPressure = (pressure.coerceIn(0f, 1f) * 0xFFFF).toInt()
        send(
            GscpProtocol.touchFrame(
                session = session,
                action = touchAction,
                pointerId = pointerId.toInt().coerceIn(0, 31),
                x = normalizedX,
                y = normalizedY,
                pressure = fixedPressure,
            ),
        )
    }

    suspend fun injectKey(action: Int, keyCode: Int) {
        if (capabilities and GscpProtocol.CAPABILITY_INPUT == 0L) return
        send(GscpProtocol.key(if (action == 0) 0 else 1, keyCode))
    }

    suspend fun setDisplayPower(on: Boolean) {
        if (capabilities and GscpProtocol.CAPABILITY_DISPLAY_POWER == 0L) return
        send(GscpProtocol.setDisplayPower(on))
    }

    fun close() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        controlJob?.cancel()
        controlJob = null
        videoJob?.cancel()
        videoJob = null
        runCatching { control?.close() }
        runCatching { video?.close() }
        control = null
        video = null
        pipeline.release()
    }

    private suspend fun openStream(): AdbChannel {
        var lastError: Throwable? = null
        repeat(20) {
            try {
                return adb.open("localabstract:$socketName")
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                delay(100)
            }
        }
        throw IOException("Cannot connect to gs-server socket $socketName", lastError)
    }

    private suspend fun runControl(channel: AdbChannel) {
        try {
            while (currentCoroutineContext().isActive) {
                val frame = readFrame(channel, GscpProtocol.CONTROL_PAYLOAD_LIMIT)
                when (frame.type) {
                    GscpProtocol.SERVER_GOODBYE -> throw IOException("gs-server ended the session")
                    GscpProtocol.NOTICE -> Log.w(TAG, "gs-server notice (${frame.payload.size} bytes)")
                    else -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onFailure(error)
        }
    }

    private suspend fun runVideo(channel: AdbChannel) {
        try {
            val header = ByteArray(GscpProtocol.MEDIA_HEADER_SIZE)
            while (currentCoroutineContext().isActive) {
                channel.readExactly(header, 0, header.size)
                val media = GscpProtocol.parseMediaHeader(header)
                if (media.size < 0 || media.size > GscpProtocol.VIDEO_PAYLOAD_LIMIT) {
                    throw IOException("Invalid media payload size ${media.size}")
                }
                val payload = ByteArray(media.size)
                if (payload.isNotEmpty()) channel.readExactly(payload, 0, payload.size)
                if (!pipeline.consume(media, payload)) requestKeyFrame()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onFailure(error)
        }
    }

    private suspend fun requestKeyFrame() {
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestMillis < KEYFRAME_REQUEST_INTERVAL_MILLIS) return
        lastKeyframeRequestMillis = now
        try {
            send(GscpProtocol.requestKeyFrame())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // The session reports the broken control channel on its own.
        }
    }

    private suspend fun send(frame: ByteArray) {
        val channel = control ?: throw IOException("GSCP control channel is not open")
        write(channel, frame)
    }

    private suspend fun write(channel: AdbChannel, frame: ByteArray) {
        writeMutex.withLock { channel.write(frame, 0, frame.size) }
    }

    private suspend fun readFrame(channel: AdbChannel, limit: Int): GscpFrame {
        val header = ByteArray(6)
        channel.readExactly(header, 0, header.size)
        val buffer = ByteBuffer.wrap(header)
        val type = buffer.short.toInt() and 0xFFFF
        val length = buffer.int
        if (length < 0 || length > limit) throw IOException("GSCP frame is too large: $length bytes")
        val payload = ByteArray(length)
        if (length > 0) channel.readExactly(payload, 0, length)
        return GscpFrame(type, payload)
    }

    private companion object {
        const val TAG = "GscpSession"
        const val HANDSHAKE_TIMEOUT_MILLIS = 15_000L
        const val HEARTBEAT_INTERVAL_MILLIS = 2_000L
        const val KEYFRAME_REQUEST_INTERVAL_MILLIS = 750L

        fun normalize(value: Int, extent: Int): Int =
            (value.coerceIn(0, extent - 1).toLong() * 0xFFFF / (extent - 1).coerceAtLeast(1)).toInt()
    }
}

private suspend fun AdbChannel.readExactly(target: ByteArray, offset: Int, length: Int) {
    var read = 0
    while (read < length) {
        val count = read(target, offset + read, length - read)
        if (count < 0) throw IOException("GSCP stream closed")
        read += count
    }
}
