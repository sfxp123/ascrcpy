package ernest.ascrcpy.scrcpy

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Wire constants and codecs for the GameScrcpy `GSCP/1` protocol (protocol version 2).
 *
 * The format is defined by `protocol/SPEC.md` of the GameScrcpy project: big-endian message
 * frames on the control channel, 20-byte media packets on the video channel, and an HMAC-SHA256
 * handshake keyed by a 16-byte token that the server reads from standard input.
 */
internal object GscpProtocol {
    const val PROTOCOL_VERSION = 2
    const val MAGIC = 0x47534350

    // Handshake (0x00xx / 0x80xx).
    const val CLIENT_HELLO = 0x0002
    const val CHANNEL_OPEN = 0x0005
    const val SERVER_HELLO = 0x8001
    const val WELCOME = 0x8003
    const val HANDSHAKE_ERROR = 0x8004
    const val CHANNEL_ACCEPTED = 0x8006

    // Input (0x01xx).
    const val TOUCH_FRAME = 0x0101
    const val KEY = 0x0102
    const val SCROLL = 0x0104

    // Media configuration (0x02xx).
    const val CONFIGURE_VIDEO = 0x0201
    const val SET_VIDEO_BITRATE = 0x0202
    const val SET_MAX_FPS = 0x0203
    const val REQUEST_KEY_FRAME = 0x0204

    // Device capabilities (0x03xx).
    const val SET_DISPLAY_POWER = 0x0303

    // Maintenance (0x04xx).
    const val PING = 0x0401
    const val GOODBYE = 0x0402
    const val RECEIVER_REPORT = 0x0403

    // Server-to-client control messages.
    const val SERVER_GOODBYE = 0x8402
    const val NOTICE = 0x8403

    const val CHANNEL_VIDEO = 1

    const val CODEC_H264 = 1

    const val KIND_SESSION = 0
    const val KIND_CONFIG = 1
    const val KIND_FRAME = 2

    const val FLAG_KEY_FRAME = 0x01
    const val FLAG_DISCARDABLE = 0x02
    const val FLAG_REPEATED = 0x04

    const val MEDIA_HEADER_SIZE = 20

    const val CONTROL_PAYLOAD_LIMIT = 256 * 1024
    const val VIDEO_PAYLOAD_LIMIT = 16 * 1024 * 1024

    const val CAPABILITY_DISPLAY_POWER = 1L shl 3
    const val CAPABILITY_INPUT = 1L shl 14

    // UDP datagram layer (SPEC chapter 10): 8-byte header, 1280-byte datagrams.
    const val DATAGRAM_HEADER_SIZE = 8
    const val DATAGRAM_MAX_SIZE = 1280
    const val DATAGRAM_MAGIC = 0x4753
    const val DATAGRAM_HANDSHAKE_CHANNEL = 15
    const val DATAGRAM_CONTROL_CHANNEL = 0
    const val DATAGRAM_VIDEO_CHANNEL = 1
    const val DATAGRAM_AUDIO_CHANNEL = 2
    const val DATAGRAM_BULK_CHANNEL = 3
    const val DATAGRAM_CONTROL_TAG_SIZE = 16

    private const val HELLO_CONTEXT = "GSCP/1 hello"
    private const val CHANNEL_CONTEXT = "GSCP/1 channel"
    private const val UDP_HELLO_CONTEXT = "GSCP/1 udp hello"
    private const val UDP_CONTROL_CONTEXT = "GSCP/1 udp control"

    /** `GS_TOKEN=<32 lowercase hex digits>\n`, the first line the server reads from stdin. */
    fun tokenLine(token: ByteArray): ByteArray {
        val hex = token.joinToString("") { byte -> "%02x".format(byte) }
        return "GS_TOKEN=$hex\n".toByteArray(Charsets.US_ASCII)
    }

    /** `proof = HMAC-SHA256(token, context ‖ nonce [‖ channel])`. */
    fun proof(token: ByteArray, context: String, nonce: ByteArray, suffix: Int = -1): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token, "HmacSHA256"))
        mac.update(context.toByteArray(Charsets.US_ASCII))
        mac.update(nonce)
        if (suffix >= 0) mac.update(suffix.toByte())
        return mac.doFinal()
    }

    fun helloProof(token: ByteArray, nonce: ByteArray): ByteArray =
        proof(token, HELLO_CONTEXT, nonce)

    fun channelProof(token: ByteArray, nonce: ByteArray, channel: Int): ByteArray =
        proof(token, CHANNEL_CONTEXT, nonce, channel)

    fun udpHelloProof(token: ByteArray, nonce: ByteArray): ByteArray =
        proof(token, UDP_HELLO_CONTEXT, nonce)

    /** `HMAC-SHA256(token, "GSCP/1 udp control" ‖ datagram[0, length))[:16]`. */
    fun udpControlTag(token: ByteArray, datagram: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token, "HmacSHA256"))
        mac.update(UDP_CONTROL_CONTEXT.toByteArray(Charsets.US_ASCII))
        mac.update(datagram, 0, length)
        return mac.doFinal().copyOf(DATAGRAM_CONTROL_TAG_SIZE)
    }

    /** magic(2) + channel(1) + reserved(1) + connection(4), the header of every UDP datagram. */
    fun datagramHeader(channel: Int, connection: Long): ByteArray =
        ByteArray(DATAGRAM_HEADER_SIZE).also { writeDatagramHeader(it, 0, channel, connection) }

    fun writeDatagramHeader(target: ByteArray, offset: Int, channel: Int, connection: Long) {
        target[offset] = (DATAGRAM_MAGIC ushr 8).toByte()
        target[offset + 1] = DATAGRAM_MAGIC.toByte()
        target[offset + 2] = channel.toByte()
        target[offset + 3] = 0
        val value = connection and 0xFFFF_FFFFL
        target[offset + 4] = (value ushr 24).toByte()
        target[offset + 5] = (value ushr 16).toByte()
        target[offset + 6] = (value ushr 8).toByte()
        target[offset + 7] = value.toByte()
    }

    /** ClientHello of the direct (UDP) handshake; the proof context differs from the tunnel one. */
    fun clientHelloUdp(
        token: ByteArray,
        nonce: ByteArray,
        clientVersion: String = "ascrcpy",
    ): ByteArray = clientHelloPayload(PROTOCOL_VERSION, clientVersion, udpHelloProof(token, nonce))

    /** type(2) + length(4) + payload, used by every control-channel message. */
    fun frame(type: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(6 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putShort(type.toShort())
            .putInt(payload.size)
            .put(payload)
            .array()

    fun clientHello(
        token: ByteArray,
        nonce: ByteArray,
        clientVersion: String = "ascrcpy",
        protocolVersion: Int = PROTOCOL_VERSION,
    ): ByteArray = clientHelloPayload(protocolVersion, clientVersion, helloProof(token, nonce))

    fun clientHelloPayload(
        protocolVersion: Int,
        clientVersion: String,
        proof: ByteArray,
    ): ByteArray {
        val name = clientVersion.toByteArray(Charsets.UTF_8)
        require(name.size <= 32) { "client version is too long" }
        require(proof.size == 32) { "the handshake proof must be 32 bytes" }
        val payload = ByteBuffer.allocate(2 + 1 + name.size + 32).order(ByteOrder.BIG_ENDIAN)
            .putShort(protocolVersion.toShort())
            .put(name.size.toByte())
            .put(name)
            .put(proof)
            .array()
        return frame(CLIENT_HELLO, payload)
    }

    fun channelOpen(token: ByteArray, nonce: ByteArray, channel: Int): ByteArray =
        channelOpenPayload(channel, channelProof(token, nonce, channel))

    fun channelOpenPayload(channel: Int, proof: ByteArray): ByteArray {
        require(proof.size == 32) { "the channel proof must be 32 bytes" }
        val payload = ByteBuffer.allocate(1 + 32).order(ByteOrder.BIG_ENDIAN)
            .put(channel.toByte())
            .put(proof)
            .array()
        return frame(CHANNEL_OPEN, payload)
    }

    /** Configures the physical display 0 at the requested codec, size, frame rate and bitrate. */
    fun configureVideo(config: ScrcpyConfig): ByteArray {
        val payload = ByteBuffer.allocate(31).order(ByteOrder.BIG_ENDIAN)
            .put(0.toByte()) // source: physical display
            .putInt(0) // displayId
            .putShort(0) // virtualWidth
            .putShort(0) // virtualHeight
            .putShort(0) // virtualDensity
            .put(CODEC_H264.toByte())
            .putShort(config.maxSize.coerceIn(0, 0xFFFF).toShort())
            .putShort(config.maxFps.coerceIn(0, 0xFFFF).toShort())
            .putInt(config.videoBitRate)
            .putShort(0) // intraRefreshMs
            .put(0.toByte()) // empty encoder name: let the server pick
            .putShort(0) // cropX
            .putShort(0) // cropY
            .putShort(0) // cropWidth
            .putShort(0) // cropHeight
            .array()
        return frame(CONFIGURE_VIDEO, payload)
    }

    /** One touch point of one `TouchFrame`; `action` is 0 down, 1 up, 2 move, 3 cancel. */
    fun touchFrame(session: Int, action: Int, pointerId: Int, x: Int, y: Int, pressure: Int): ByteArray {
        val payload = ByteBuffer.allocate(3 + 8).order(ByteOrder.BIG_ENDIAN)
            .putShort(session.toShort())
            .put(1.toByte())
            .put(action.toByte())
            .put(pointerId.toByte())
            .putShort(x.coerceIn(0, 0xFFFF).toShort())
            .putShort(y.coerceIn(0, 0xFFFF).toShort())
            .putShort(pressure.coerceIn(0, 0xFFFF).toShort())
            .array()
        return frame(TOUCH_FRAME, payload)
    }

    fun key(action: Int, keyCode: Int): ByteArray {
        val payload = ByteBuffer.allocate(11).order(ByteOrder.BIG_ENDIAN)
            .put(action.toByte())
            .putInt(keyCode)
            .putInt(0) // metaState
            .putShort(0) // repeat
            .array()
        return frame(KEY, payload)
    }

    fun setDisplayPower(on: Boolean): ByteArray =
        frame(SET_DISPLAY_POWER, byteArrayOf(if (on) 1 else 0))

    fun requestKeyFrame(): ByteArray = frame(REQUEST_KEY_FRAME, ByteArray(0))

    fun ping(nonce: Int, clientTimeUs: Long): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(nonce)
            .putLong(clientTimeUs)
            .array()
            .let { frame(PING, it) }

    /**
     * Receiver feedback: the server uses the loss counts to raise the video parity ratio and the
     * delay/byte counters to adapt the encoder bitrate (SPEC 10.7).
     */
    fun receiverReport(
        videoSession: Int,
        intervalUs: Long,
        frames: Int,
        bytes: Long,
        delayMinUs: Long,
        delayMeanUs: Long,
        delayMaxUs: Long,
        roundTripUs: Long,
        lostPackets: Long,
        recoveredPackets: Long,
    ): ByteArray {
        val payload = ByteBuffer.allocate(48).order(ByteOrder.BIG_ENDIAN)
            .putShort(videoSession.coerceIn(0, 0xFFFF).toShort())
            .putInt(intervalUs.coerceIn(0, 0xFFFFFFFFL).toInt())
            .putShort(frames.coerceIn(0, 0xFFFF).toShort())
            .putInt(bytes.coerceIn(0, 0xFFFFFFFFL).toInt())
            .putLong(delayMinUs)
            .putLong(delayMeanUs)
            .putLong(delayMaxUs)
            .putInt(roundTripUs.coerceIn(0, 0xFFFFFFFFL).toInt())
            .putInt(lostPackets.coerceIn(0, 0xFFFFFFFFL).toInt())
            .putInt(recoveredPackets.coerceIn(0, 0xFFFFFFFFL).toInt())
            .array()
        return frame(RECEIVER_REPORT, payload)
    }

    /** Validates the `ServerHello` payload and returns the per-connection nonce. */
    fun parseServerHello(payload: ByteArray): ByteArray {
        if (payload.size != 22) throw IOException("ServerHello has ${payload.size} bytes, expected 22")
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        if (buffer.int != MAGIC) throw IOException("ServerHello has a bad magic")
        val version = buffer.short.toInt() and 0xFFFF
        if (version != PROTOCOL_VERSION) {
            throw IOException("GameScrcpy protocol $version is not supported (need $PROTOCOL_VERSION)")
        }
        return ByteArray(16).also { buffer.get(it) }
    }

    fun parseChannelAccepted(payload: ByteArray): Int {
        if (payload.size != 1) throw IOException("ChannelAccepted has ${payload.size} bytes, expected 1")
        return payload[0].toInt() and 0xFF
    }

    fun parseHandshakeError(payload: ByteArray): String {
        if (payload.size < 2) throw IOException("HandshakeError is truncated")
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val code = buffer.short.toInt() and 0xFFFF
        val reader = PayloadReader(buffer)
        return "handshake rejected (code $code): ${reader.str16(1024)}"
    }

    fun parseWelcome(payload: ByteArray): GscpWelcome {
        val reader = PayloadReader(ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN))
        val serverVersion = reader.str8(32)
        val manufacturer = reader.str8(64)
        val model = reader.str8(64)
        val androidRelease = reader.str8(32)
        val sdkInt = reader.u16()
        val serialNo = reader.str8(64)

        val displayCount = reader.u8()
        if (displayCount > 16) throw IOException("Welcome lists $displayCount displays")
        repeat(displayCount) { reader.skip(23) }

        val encoderCount = reader.u8()
        if (encoderCount > 32) throw IOException("Welcome lists $encoderCount encoders")
        repeat(encoderCount) {
            reader.u8() // codec
            reader.str8(128) // name
            reader.u8() // hardware
        }

        reader.u8() // audio status
        val capabilities = reader.u32()
        val resumed = reader.u8() != 0
        if (reader.remaining != 0) throw IOException("Welcome has trailing bytes")
        return GscpWelcome(
            serverVersion = serverVersion,
            manufacturer = manufacturer,
            model = model,
            androidRelease = androidRelease,
            sdkInt = sdkInt,
            serialNo = serialNo,
            capabilities = capabilities,
            resumed = resumed,
        )
    }

    /** Session description of a kind-0 video packet: codec, frame size and rotation crop. */
    fun parseVideoSession(payload: ByteArray): GscpVideoSession {
        if (payload.size != 14 && payload.size != 22) {
            throw IOException("Video session description has ${payload.size} bytes")
        }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val codec = buffer.get().toInt() and 0xFF
        val width = buffer.short.toInt() and 0xFFFF
        val height = buffer.short.toInt() and 0xFFFF
        if (codec != CODEC_H264) throw IOException("Unsupported video codec $codec")
        if (width <= 0 || height <= 0) throw IOException("Invalid video size ${width}x$height")
        return GscpVideoSession(codec, width, height)
    }

    fun parseMediaHeader(header: ByteArray): GscpMediaHeader {
        if (header.size < MEDIA_HEADER_SIZE) throw IOException("Media header is truncated")
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        return GscpMediaHeader(
            kind = buffer.get().toInt() and 0xFF,
            flags = buffer.get().toInt() and 0xFF,
            session = buffer.short.toInt() and 0xFFFF,
            ptsUs = buffer.long,
            encodeDelayUs = buffer.int.toLong() and 0xFFFFFFFFL,
            size = buffer.int,
        )
    }

    private class PayloadReader(private val buffer: ByteBuffer) {
        val remaining: Int get() = buffer.remaining()

        fun u8(): Int {
            require(1)
            return buffer.get().toInt() and 0xFF
        }

        fun u16(): Int {
            require(2)
            return buffer.short.toInt() and 0xFFFF
        }

        fun u32(): Long {
            require(4)
            return buffer.int.toLong() and 0xFFFFFFFFL
        }

        fun str8(maxBytes: Int): String {
            val length = u8()
            if (length > maxBytes) throw IOException("GSCP string of $length bytes exceeds $maxBytes")
            return String(bytes(length), Charsets.UTF_8)
        }

        fun str16(maxBytes: Int): String {
            require(2)
            val length = buffer.short.toInt() and 0xFFFF
            if (length > maxBytes) throw IOException("GSCP string of $length bytes exceeds $maxBytes")
            return String(bytes(length), Charsets.UTF_8)
        }

        fun bytes(length: Int): ByteArray {
            require(length)
            return ByteArray(length).also { buffer.get(it) }
        }

        fun skip(length: Int) {
            require(length)
            buffer.position(buffer.position() + length)
        }

        private fun require(length: Int) {
            if (buffer.remaining() < length) throw IOException("GSCP payload is truncated")
        }
    }
}

internal data class GscpWelcome(
    val serverVersion: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val serialNo: String,
    val capabilities: Long,
    val resumed: Boolean,
)

internal data class GscpVideoSession(val codec: Int, val width: Int, val height: Int)

internal data class GscpMediaHeader(
    val kind: Int,
    val flags: Int,
    val session: Int,
    val ptsUs: Long,
    val encodeDelayUs: Long,
    val size: Int,
)

internal class GscpFrame(val type: Int, val payload: ByteArray)
