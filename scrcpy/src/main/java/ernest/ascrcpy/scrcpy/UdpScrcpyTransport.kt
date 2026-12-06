package ernest.ascrcpy.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Wire constants for the `scrcpy-py-ddlx` network transport: a direct TCP control connection
 * plus a UDP video stream, instead of scrcpy's `localabstract` ADB tunnels.
 *
 * The values mirror `com.genymobile.scrcpy.udp.UdpMediaSender` and `CapabilityNegotiation` in the
 * fork's server, so both sides must stay in sync.
 */
internal object UdpScrcpyProtocol {
    const val DISCOVERY_PORT = 27183
    const val CONTROL_PORT = 27184
    const val VIDEO_PORT = 27185
    const val FILE_PORT = 27187

    const val WAKE_REQUEST = "WAKE_UP"
    const val TERMINATE_REQUEST = "SCRCPY_TERMINATE"

    const val DEVICE_NAME_LENGTH = 64
    const val CLIENT_CONFIG_SIZE = 32

    /** seq(4) + timestamp(8) + flags(4) + send_time_ns(8) */
    const val UDP_HEADER_SIZE = 24
    const val FLAG_FRAGMENTED = 1 shl 31
    const val FLAG_FEC_DATA = 1 shl 2
    const val FLAG_FEC_PARITY = 1 shl 3

    /** pts_flags(8) + payload_size(4) */
    const val PACKET_HEADER_SIZE = 12
    const val PACKET_FLAG_CONFIG = 1L shl 63
    const val PACKET_FLAG_KEY_FRAME = 1L shl 62
    const val PTS_MASK = PACKET_FLAG_KEY_FRAME - 1

    const val CONFIG_VIDEO_ENABLED = 0x02
    const val CODEC_H264 = 0x68323634

    const val MAX_DATAGRAM_SIZE = 65_507
    const val MAX_PACKET_SIZE = 16 * 1024 * 1024
}

/** Sends a single `WAKE_UP` datagram; safe to repeat while the server is still starting. */
internal fun sendWakeUdp(host: String) {
    runCatching {
        DatagramSocket().use { socket ->
            val payload = UdpScrcpyProtocol.WAKE_REQUEST.toByteArray(Charsets.UTF_8)
            socket.send(
                DatagramPacket(
                    payload,
                    payload.size,
                    InetAddress.getByName(host),
                    UdpScrcpyProtocol.DISCOVERY_PORT,
                ),
            )
        }
    }
}

/** Sends `WAKE_UP` so a stay-alive server starts listening for a control connection. */
internal suspend fun wakeUdpServer(host: String) = withContext(Dispatchers.IO) {
    runCatching {
        DatagramSocket().use { socket ->
            val payload = UdpScrcpyProtocol.WAKE_REQUEST.toByteArray(Charsets.UTF_8)
            val address = InetAddress.getByName(host)
            repeat(3) {
                socket.send(DatagramPacket(payload, payload.size, address, UdpScrcpyProtocol.DISCOVERY_PORT))
                try {
                    socket.soTimeout = 300
                    val reply = DatagramPacket(ByteArray(64), 64)
                    socket.receive(reply)
                    val text = String(reply.data, 0, reply.length, Charsets.UTF_8).trim()
                    if (text.contains("WAKE_ACK")) return@use
                } catch (_: SocketTimeoutException) {
                    // The server may already be awake and no longer acknowledge wake requests.
                }
            }
        }
    }
}

/** Best-effort `SCRCPY_TERMINATE` so a stay-alive server does not keep the ports occupied. */
internal fun terminateUdpServer(host: String) {
    runCatching {
        DatagramSocket().use { socket ->
            val payload = UdpScrcpyProtocol.TERMINATE_REQUEST.toByteArray(Charsets.UTF_8)
            socket.send(
                DatagramPacket(
                    payload,
                    payload.size,
                    InetAddress.getByName(host),
                    UdpScrcpyProtocol.DISCOVERY_PORT,
                ),
            )
        }
    }
}

/**
 * Performs the network-mode handshake on an accepted control socket and returns the video size.
 *
 * The server sends a dummy byte, the 64-byte device name, then the capability list; the client
 * answers with its 32-byte configuration. The first UDP datagram then carries the codec metadata.
 */
internal suspend fun receiveUdpHandshake(
    control: Socket,
    video: DatagramSocket,
    config: ScrcpyConfig,
): VideoSize = withContext(Dispatchers.IO) {
    control.soTimeout = HANDSHAKE_TIMEOUT_MILLIS
    val input = DataInputStream(control.getInputStream())

    input.readUnsignedByte() // send_dummy_byte
    input.readExactly(UdpScrcpyProtocol.DEVICE_NAME_LENGTH)
    input.readInt() // physical screen width
    input.readInt() // physical screen height

    val videoEncoderCount = input.readUnsignedByte()
    var hasH264 = false
    repeat(videoEncoderCount) {
        val codecId = input.readInt()
        input.readInt() // flags
        input.readInt() // priority
        if (codecId == UdpScrcpyProtocol.CODEC_H264) hasH264 = true
    }
    val audioEncoderCount = input.readUnsignedByte()
    repeat(audioEncoderCount) {
        input.readInt()
        input.readInt()
        input.readInt()
    }
    check(hasH264) { "Target exposes no H.264 encoder" }

    val clientConfig = ByteBuffer.allocate(UdpScrcpyProtocol.CLIENT_CONFIG_SIZE)
        .order(ByteOrder.BIG_ENDIAN)
        .putInt(UdpScrcpyProtocol.CODEC_H264)
        .putInt(0) // audio codec: disabled
        .putInt(config.videoBitRate)
        .putInt(0) // audio bitrate
        .putInt(config.maxFps)
        .putInt(UdpScrcpyProtocol.CONFIG_VIDEO_ENABLED)
        .putInt(0) // reserved
        .putFloat(10f) // key frame interval, seconds
        .array()
    control.getOutputStream().apply {
        write(clientConfig)
        flush()
    }

    readVideoMetadata(video)
}

private fun readVideoMetadata(video: DatagramSocket): VideoSize {
    video.soTimeout = VIDEO_TIMEOUT_MILLIS
    val buffer = ByteArray(UdpScrcpyProtocol.MAX_DATAGRAM_SIZE)
    val packet = DatagramPacket(buffer, buffer.size)
    video.receive(packet)

    val header = UdpScrcpyProtocol.UDP_HEADER_SIZE
    if (packet.length < header + UdpScrcpyProtocol.PACKET_HEADER_SIZE + 12) {
        throw IOException("Video metadata datagram is too short: ${packet.length} bytes")
    }
    val data = ByteBuffer.wrap(buffer, header, packet.length - header)
        .order(ByteOrder.BIG_ENDIAN)
    val ptsAndFlags = data.long
    val payloadSize = data.int
    if ((ptsAndFlags and UdpScrcpyProtocol.PACKET_FLAG_CONFIG) == 0L) {
        throw IOException("Expected a codec metadata packet, received a media packet")
    }
    if (payloadSize < 12) throw IOException("Invalid codec metadata size: $payloadSize")
    val codecId = data.int
    val width = data.int
    val height = data.int
    if (codecId != UdpScrcpyProtocol.CODEC_H264) {
        throw IOException("Unsupported codec from server: 0x${codecId.toString(16)}")
    }
    require(width > 0 && height > 0) { "Invalid video size: ${width}x$height" }
    return VideoSize(width, height)
}

/**
 * Receives the UDP video stream of the network transport, reassembles fragments, and feeds the
 * decrypted H.264 access units to a `MediaCodec` decoder.
 *
 * Every datagram starts with a 24-byte transport header, followed by the regular 12-byte scrcpy
 * packet header. Large frames are split and flagged with [UdpScrcpyProtocol.FLAG_FRAGMENTED];
 * fragments of the same frame share the timestamp in the transport header.
 */
internal class UdpVideoStreamDecoder(
    private val socket: DatagramSocket,
    private val surface: Surface,
    initialSize: VideoSize,
    private val onVideoSize: (VideoSize) -> Unit,
    private val onKeyframeRequest: suspend () -> Unit,
    private val onReceiverReport: suspend (intervalMs: Int, received: Int, lost: Int, bytes: Int, queueDelayMs: Int) -> Unit,
) {
    private class FragmentBuffer {
        val parts = TreeMap<Int, ByteArray>()
        var expectedSize = -1
        var receivedSize = 0
        var lastUpdate = System.currentTimeMillis()
    }

    private var decoder: MediaCodec? = null
    private var size: VideoSize? = initialSize
    private var csd: ByteArray? = null
    private var fecWarned = false
    private var lastSequence: Int? = null
    private var missingDatagrams = 0
    private var lastKeyframeRequestMillis = 0L

    // Windowed statistics sent to the server so it can adapt the bit rate and recover from loss.
    private var reportWindowStartMillis = System.currentTimeMillis()
    private var windowReceived = 0
    private var windowLost = 0
    private var windowBytes = 0L
    private var windowQueueDelayMs = 0
    private var delayBaselineMs = Long.MIN_VALUE
    private var delayBaselineAtMillis = 0L

    suspend fun run() {
        socket.soTimeout = 1_000
        val buffer = ByteArray(UdpScrcpyProtocol.MAX_DATAGRAM_SIZE)
        val packet = DatagramPacket(buffer, buffer.size)
        val fragments = HashMap<Long, FragmentBuffer>()
        try {
            while (currentCoroutineContext().isActive) {
                packet.length = buffer.size
                try {
                    socket.receive(packet)
                    handleDatagram(packet.data, packet.length, fragments)
                } catch (_: SocketTimeoutException) {
                    // A static screen produces no packets; keep draining the decoder.
                } catch (error: IOException) {
                    if (!currentCoroutineContext().isActive) break
                    throw error
                }
                drain()
                pruneFragments(fragments)
                sendReceiverReportIfDue()
            }
        } finally {
            releaseDecoder()
        }
    }

    private suspend fun handleDatagram(data: ByteArray, length: Int, fragments: HashMap<Long, FragmentBuffer>) {
        if (length < UdpScrcpyProtocol.UDP_HEADER_SIZE + 4) return
        windowReceived++
        windowBytes += length
        val header = ByteBuffer.wrap(data, 0, length).order(ByteOrder.BIG_ENDIAN)
        val sequence = header.int
        val timestamp = header.long
        val flags = header.int
        // 8 bytes of send_time_ns follow; fragments add a 4-byte fragment index.

        trackSequence(sequence)
        discardLostFrames(fragments, timestamp)

        if ((flags and UdpScrcpyProtocol.FLAG_FEC_DATA) != 0 ||
            (flags and UdpScrcpyProtocol.FLAG_FEC_PARITY) != 0
        ) {
            if (!fecWarned) {
                fecWarned = true
            }
            return
        }

        val bodyOffset = UdpScrcpyProtocol.UDP_HEADER_SIZE
        if ((flags and UdpScrcpyProtocol.FLAG_FRAGMENTED) == 0) {
            handlePacket(data, bodyOffset, length)
            return
        }

        if (length < bodyOffset + 4) return
        val fragmentIndex = ByteBuffer.wrap(data, bodyOffset, 4).order(ByteOrder.BIG_ENDIAN).int
        val part = data.copyOfRange(bodyOffset + 4, length)
        reassemble(fragments, timestamp, fragmentIndex, part)
    }

    /**
     * Counts datagrams the server sent but we never received. A lost P-frame leaves the decoder
     * referencing a frame it never applied, so the picture stays corrupted until the next key
     * frame; asking for a new one immediately bounds that to a single round trip.
     */
    private suspend fun trackSequence(sequence: Int) {
        val previous = lastSequence
        lastSequence = sequence
        if (previous == null || sequence <= previous) return
        val gap = sequence - previous - 1
        missingDatagrams += gap
        windowLost += gap
        if (missingDatagrams >= LOSS_THRESHOLD_DATAGRAMS) {
            missingDatagrams = 0
            requestKeyframe()
        }
    }

    /** Drops a fragmented frame that can no longer be completed and asks for a new key frame. */
    private suspend fun discardLostFrames(
        fragments: HashMap<Long, FragmentBuffer>,
        timestamp: Long,
    ) {
        if (fragments.isEmpty()) return
        val now = System.currentTimeMillis()
        val lost = fragments.entries.filter { (frameTimestamp, buffer) ->
            frameTimestamp < timestamp && now - buffer.lastUpdate >= FRAGMENT_GRACE_MILLIS
        }
        if (lost.isEmpty()) return
        lost.forEach { fragments.remove(it.key) }
        requestKeyframe()
    }

    private suspend fun requestKeyframe() {
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestMillis < KEYFRAME_REQUEST_INTERVAL_MILLIS) return
        lastKeyframeRequestMillis = now
        try {
            onKeyframeRequest()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // Best effort: the same lossy link may also drop the control write.
        }
    }

    private suspend fun reassemble(
        fragments: HashMap<Long, FragmentBuffer>,
        timestamp: Long,
        index: Int,
        part: ByteArray,
    ) {
        val buffer = fragments.getOrPut(timestamp) { FragmentBuffer() }
        if (index == 0 && part.size >= UdpScrcpyProtocol.PACKET_HEADER_SIZE) {
            val payloadSize = ByteBuffer.wrap(part, 8, 4).order(ByteOrder.BIG_ENDIAN).int
            if (payloadSize in 0..UdpScrcpyProtocol.MAX_PACKET_SIZE) {
                buffer.expectedSize = UdpScrcpyProtocol.PACKET_HEADER_SIZE + payloadSize
            }
        }
        if (buffer.parts.put(index, part) == null) {
            buffer.receivedSize += part.size
        }
        buffer.lastUpdate = System.currentTimeMillis()

        val expected = buffer.expectedSize
        if (expected > 0 && buffer.receivedSize >= expected) {
            val joined = ByteArray(buffer.receivedSize)
            var offset = 0
            for (piece in buffer.parts.values) {
                System.arraycopy(piece, 0, joined, offset, piece.size)
                offset += piece.size
            }
            fragments.remove(timestamp)
            handlePacket(joined, 0, joined.size)
        }
    }

    private fun pruneFragments(fragments: HashMap<Long, FragmentBuffer>) {
        if (fragments.size <= 8) return
        val now = System.currentTimeMillis()
        fragments.entries.removeAll { now - it.value.lastUpdate > 3_000 }
    }

    private suspend fun handlePacket(data: ByteArray, offset: Int, length: Int) {
        if (length - offset < UdpScrcpyProtocol.PACKET_HEADER_SIZE) return
        val header = ByteBuffer.wrap(data, offset, length - offset).order(ByteOrder.BIG_ENDIAN)
        val ptsAndFlags = header.long
        val payloadSize = header.int
        val payloadStart = offset + UdpScrcpyProtocol.PACKET_HEADER_SIZE
        if (payloadSize < 0 || payloadStart + payloadSize > length) return

        if ((ptsAndFlags and UdpScrcpyProtocol.PACKET_FLAG_CONFIG) != 0L) {
            if (payloadSize == 12 && size == null) {
                val meta = ByteBuffer.wrap(data, payloadStart, 12).order(ByteOrder.BIG_ENDIAN)
                val codecId = meta.int
                val width = meta.int
                val height = meta.int
                if (codecId == UdpScrcpyProtocol.CODEC_H264 && width > 0 && height > 0) {
                    size = VideoSize(width, height)
                    onVideoSize(VideoSize(width, height))
                }
            } else if (payloadSize > 0) {
                csd = data.copyOfRange(payloadStart, payloadStart + payloadSize)
            }
            return
        }

        val videoSize = size ?: return
        recordQueueDelay(ptsAndFlags and UdpScrcpyProtocol.PTS_MASK)
        val codec = decoder ?: createDecoder(videoSize)
        if (!queue(codec, data, payloadStart, payloadSize, ptsAndFlags)) requestKeyframe()
    }

    /**
     * Measures how much later a complete frame arrived than the best frame seen recently.
     *
     * The device encoder clock and this clock are independent, so the absolute difference is
     * meaningless; only the growth above a rolling minimum is the delay the path adds under load.
     */
    private fun recordQueueDelay(ptsUs: Long) {
        if (ptsUs <= 0) return
        val now = System.currentTimeMillis()
        val delay = now - ptsUs / 1000
        if (delayBaselineMs == Long.MIN_VALUE || now - delayBaselineAtMillis >= DELAY_BASELINE_RESET_MILLIS) {
            delayBaselineMs = delay
            delayBaselineAtMillis = now
        } else if (delay < delayBaselineMs) {
            delayBaselineMs = delay
        }
        val queueDelay = (delay - delayBaselineMs).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        if (queueDelay > windowQueueDelayMs) windowQueueDelayMs = queueDelay
    }

    /**
     * Sends the accumulated statistics every [REPORT_INTERVAL_MILLIS]. Only loss and queueing delay
     * are actionable by the server; throughput depends on the scene and on VBR, so it is not used.
     */
    private suspend fun sendReceiverReportIfDue() {
        val now = System.currentTimeMillis()
        val interval = now - reportWindowStartMillis
        if (interval < REPORT_INTERVAL_MILLIS) return
        val received = windowReceived
        val lost = windowLost
        val bytes = windowBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val queueDelay = windowQueueDelayMs
        windowReceived = 0
        windowLost = 0
        windowBytes = 0
        windowQueueDelayMs = 0
        reportWindowStartMillis = now
        try {
            onReceiverReport(interval.toInt(), received, lost, bytes, queueDelay)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // Best effort: the next window reports again.
        }
    }

    private fun createDecoder(videoSize: VideoSize): MediaCodec {
        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            videoSize.width,
            videoSize.height,
        )
        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
        csd?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, surface, null, 0)
            start()
        }.also { decoder = it }
    }

    private fun queue(
        codec: MediaCodec,
        data: ByteArray,
        offset: Int,
        size: Int,
        ptsAndFlags: Long,
    ): Boolean {
        val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) return false
        val input = codec.getInputBuffer(index)
        if (input == null) {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            return false
        }
        input.clear()
        input.put(data, offset, size)
        val pts = ptsAndFlags and UdpScrcpyProtocol.PTS_MASK
        val flags = if ((ptsAndFlags and UdpScrcpyProtocol.PACKET_FLAG_KEY_FRAME) != 0L) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
        codec.queueInputBuffer(index, 0, size, pts, flags)
        return true
    }

    private fun drain() {
        val codec = decoder ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) return
            codec.releaseOutputBuffer(index, true)
        }
    }

    private fun releaseDecoder() {
        decoder?.runCatching { stop() }
        decoder?.release()
        decoder = null
    }

    private companion object {
        const val INPUT_TIMEOUT_US = 10_000L

        /** A fragmented frame whose remaining parts have not arrived for this long is unrecoverable. */
        const val FRAGMENT_GRACE_MILLIS = 150L

        /** Missing datagrams tolerated before asking for a key frame. */
        const val LOSS_THRESHOLD_DATAGRAMS = 3

        /** Do not flood the server with PLI requests while the link keeps dropping packets. */
        const val KEYFRAME_REQUEST_INTERVAL_MILLIS = 750L

        /** Receiver statistics are reported to the server at this period. */
        const val REPORT_INTERVAL_MILLIS = 200L

        /** Re-anchor the queue delay baseline so independent clock drift cannot look like congestion. */
        const val DELAY_BASELINE_RESET_MILLIS = 10_000L
    }
}

private const val HANDSHAKE_TIMEOUT_MILLIS = 8_000
private const val VIDEO_TIMEOUT_MILLIS = 10_000

private suspend fun DataInputStream.readExactly(length: Int): ByteArray {
    val result = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val count = read(result, offset, length - offset)
        if (count < 0) throw IOException("Unexpected end of control stream")
        offset += count
    }
    return result
}
