package ernest.ascrcpy.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Decodes the H.264 packets of a GSCP/1 video channel onto a [Surface].
 *
 * A packet is a 20-byte media header ([GscpProtocol.parseMediaHeader]) followed by `size` bytes of
 * payload. Both transports (ADB streams and UDP datagrams) feed the same packets here, so the
 * codec, configuration and session handling live in one place.
 */
internal class GscpVideoPipeline(
    private val surface: Surface,
    private val onVideoSize: (VideoSize) -> Unit,
) {
    private var decoder: MediaCodec? = null
    private var csd: ByteArray? = null
    private var size: VideoSize? = null

    /** Session number of the current encoder session; input frames must match it. */
    @Volatile
    var session = 0
        private set

    /**
     * Consumes one media packet. Returns false when the frame could not be queued and the caller
     * should ask the server for a key frame.
     */
    fun consume(media: GscpMediaHeader, payload: ByteArray, payloadOffset: Int = 0): Boolean {
        if (media.size < 0 || payloadOffset + media.size > payload.size) {
            throw IOException("GSCP media payload is truncated")
        }
        return when (media.kind) {
            GscpProtocol.KIND_SESSION -> {
                val info = GscpProtocol.parseVideoSession(
                    payload.copyOfRange(payloadOffset, payloadOffset + media.size),
                )
                releaseDecoder()
                csd = null
                session = media.session
                val videoSize = VideoSize(info.width, info.height)
                size = videoSize
                Log.i(TAG, "video session ${media.session}: ${info.width}x${info.height} h264")
                onVideoSize(videoSize)
                true
            }
            GscpProtocol.KIND_CONFIG -> {
                csd = payload.copyOfRange(payloadOffset, payloadOffset + media.size)
                // The next frame rebuilds the codec with this configuration. Datagrams may
                // reorder, so a frame that arrived before this packet must not pin a codec
                // without the SPS/PPS.
                releaseDecoder()
                true
            }
            GscpProtocol.KIND_FRAME -> {
                if ((media.flags and GscpProtocol.FLAG_REPEATED) != 0 || media.size == 0) {
                    true
                } else {
                    val videoSize = size ?: return true
                    val codec = decoder ?: createDecoder(videoSize)
                    val queued = queue(codec, payload, payloadOffset, media)
                    drain()
                    queued
                }
            }
            else -> throw IOException("Unknown GSCP media kind ${media.kind}")
        }
    }

    fun release() {
        releaseDecoder()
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
        payload: ByteArray,
        offset: Int,
        media: GscpMediaHeader,
    ): Boolean {
        val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) return false
        val input = codec.getInputBuffer(index) ?: return false
        input.clear()
        if (input.remaining() < media.size) {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            return false
        }
        input.put(payload, offset, media.size)
        val flags = if ((media.flags and GscpProtocol.FLAG_KEY_FRAME) != 0) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
        codec.queueInputBuffer(index, 0, media.size, media.ptsUs, flags)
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
        const val TAG = "GscpVideo"
        const val INPUT_TIMEOUT_US = 10_000L
    }
}
