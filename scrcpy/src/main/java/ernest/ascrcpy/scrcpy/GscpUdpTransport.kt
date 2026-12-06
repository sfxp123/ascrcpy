package ernest.ascrcpy.scrcpy

import android.util.Log
import android.view.Surface
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A mirroring session with the GameScrcpy server over its native UDP transport: video datagrams on
 * channel 1 and a reliable, HMAC-tagged control stream on channel 0. The session token still comes
 * from the ADB shell that launches `gs-server`, but no video or input traffic goes through ADB.
 */
internal class GscpUdpSession(
    private val token: ByteArray,
    private val host: String,
    private val port: Int,
    private val config: ScrcpyConfig,
    private val surface: Surface,
    private val scope: CoroutineScope,
    private val onVideoSize: (VideoSize) -> Unit,
    private val onFailure: (Throwable) -> Unit,
) {
    private val pipeline = GscpVideoPipeline(surface, onVideoSize)
    private val welcome = CompletableDeferred<ByteArray>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val decoded = Channel<VideoPacket>(Channel.BUFFERED)

    private var socket: DatagramSocket? = null
    private var control: UdpReliableControl? = null
    private var connection = 0L

    @Volatile private var closed = false
    @Volatile private var videoOpened = false
    @Volatile private var capabilities = 0L

    private var receiverJob: Job? = null
    private var senderJob: Job? = null
    private var decodeJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reportJob: Job? = null
    private var pingNonce = 0
    @Volatile private var lastKeyframeRequestMillis = 0L
    private val stats = ReceiverStats()
    @Volatile private var videoSession = 0

    suspend fun start() {
        val remote = InetSocketAddress(host, port)
        val datagrams = withContext(Dispatchers.IO) {
            DatagramSocket().apply {
                receiveBufferSize = RECEIVE_BUFFER_BYTES
                connect(remote)
            }
        }
        socket = datagrams
        connection = handshake(datagrams)
        withContext(Dispatchers.IO) { datagrams.soTimeout = 0 }
        control = UdpReliableControl(token, connection)

        receiverJob = scope.launch(Dispatchers.IO) { receiveLoop(datagrams) }
        senderJob = scope.launch(Dispatchers.IO) { sendLoop(datagrams) }
        decodeJob = scope.launch(Dispatchers.IO) { decodeLoop() }

        val welcomePayload = withTimeout(WELCOME_TIMEOUT_MILLIS) { welcome.await() }
        val info = GscpProtocol.parseWelcome(welcomePayload)
        capabilities = info.capabilities
        Log.i(
            TAG,
            "udp welcome from ${info.manufacturer} ${info.model} (Android ${info.androidRelease}, " +
                "sdk ${info.sdkInt}), capabilities=0x${info.capabilities.toString(16)}",
        )

        withTimeout(VIDEO_OPEN_TIMEOUT_MILLIS) {
            while (!videoOpened) delay(VIDEO_OPEN_POLL_MILLIS)
        }
        sendControl(GscpProtocol.configureVideo(config))
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MILLIS)
                runCatching { sendControl(GscpProtocol.ping(pingNonce++, System.nanoTime() / 1_000)) }
            }
        }
        reportJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(REPORT_INTERVAL_MILLIS)
                sendReport()
            }
        }
    }

    fun injectTouch(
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
        val touchAction = when (action) {
            5 -> 0
            6 -> 1
            0, 1, 2, 3 -> action
            else -> return
        }
        val normalizedX = normalize(x, screenSize.width)
        val normalizedY = normalize(y, screenSize.height)
        val fixedPressure = (pressure.coerceIn(0f, 1f) * 0xFFFF).toInt()
        sendControl(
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

    fun injectKey(action: Int, keyCode: Int) {
        if (capabilities and GscpProtocol.CAPABILITY_INPUT == 0L) return
        sendControl(GscpProtocol.key(if (action == 0) 0 else 1, keyCode))
    }

    fun setDisplayPower(on: Boolean) {
        if (capabilities and GscpProtocol.CAPABILITY_DISPLAY_POWER == 0L) return
        sendControl(GscpProtocol.setDisplayPower(on))
    }

    fun close() {
        if (closed) return
        closed = true
        heartbeatJob?.cancel()
        heartbeatJob = null
        reportJob?.cancel()
        reportJob = null
        decodeJob?.cancel()
        decodeJob = null
        decoded.close()
        senderJob?.cancel()
        senderJob = null
        receiverJob?.cancel()
        receiverJob = null
        runCatching { socket?.close() }
        socket = null
        control = null
        pipeline.release()
    }

    private suspend fun handshake(datagrams: DatagramSocket): Long = withContext(Dispatchers.IO) {
        datagrams.soTimeout = HANDSHAKE_RETRY_MILLIS
        val knock = GscpProtocol.datagramHeader(GscpProtocol.DATAGRAM_HANDSHAKE_CHANNEL, 0)
        var clientHello: ByteArray? = null
        val started = System.nanoTime()
        var lastSent = 0L
        val buffer = ByteArray(GscpProtocol.DATAGRAM_MAX_SIZE + 1)
        val packet = DatagramPacket(buffer, buffer.size)
        var accepted = 0L
        while (true) {
            val now = System.nanoTime()
            if (now - started >= HANDSHAKE_TIMEOUT_NANOS) {
                throw IOException("gs-server did not answer the UDP handshake")
            }
            if (now - lastSent >= HANDSHAKE_RETRY_NANOS) {
                send(clientHello ?: knock)
                lastSent = now
            }
            packet.length = buffer.size
            val length = try {
                datagrams.receive(packet)
                packet.length
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (length < GscpProtocol.DATAGRAM_HEADER_SIZE) continue
            if (readU16(buffer, 0) != GscpProtocol.DATAGRAM_MAGIC) continue
            if (readU8(buffer, 2) != GscpProtocol.DATAGRAM_HANDSHAKE_CHANNEL) continue
            if (readU8(buffer, 3) != 0) continue
            val id = readU32(buffer, 4)
            if (length == GscpProtocol.DATAGRAM_HEADER_SIZE) {
                if (clientHello != null && id != 0L) {
                    accepted = id
                    break
                }
                continue
            }
            val type = readU16(buffer, 8)
            val frameLength = readU32(buffer, 10)
            if (frameLength < 0 || FRAME_HEADER_SIZE + frameLength > length - GscpProtocol.DATAGRAM_HEADER_SIZE) {
                continue
            }
            val payload = buffer.copyOfRange(
                GscpProtocol.DATAGRAM_HEADER_SIZE + FRAME_HEADER_SIZE,
                GscpProtocol.DATAGRAM_HEADER_SIZE + FRAME_HEADER_SIZE + frameLength.toInt(),
            )
            when (type) {
                GscpProtocol.SERVER_HELLO -> {
                    val nonce = GscpProtocol.parseServerHello(payload)
                    clientHello = GscpProtocol.datagramHeader(GscpProtocol.DATAGRAM_HANDSHAKE_CHANNEL, 0) +
                        GscpProtocol.clientHelloUdp(token, nonce)
                    lastSent = 0
                }
                GscpProtocol.HANDSHAKE_ERROR -> throw IOException(GscpProtocol.parseHandshakeError(payload))
            }
        }
        accepted
    }

    private suspend fun receiveLoop(datagrams: DatagramSocket) {
        val buffer = ByteArray(GscpProtocol.DATAGRAM_MAX_SIZE + 1)
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            while (!closed && currentCoroutineContext().isActive) {
                packet.length = buffer.size
                val length = try {
                    datagrams.receive(packet)
                    packet.length
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: PortUnreachableException) {
                    continue
                } catch (error: SocketException) {
                    if (closed) return
                    throw error
                }
                if (length < GscpProtocol.DATAGRAM_HEADER_SIZE) continue
                if (readU16(buffer, 0) != GscpProtocol.DATAGRAM_MAGIC) continue
                if (readU8(buffer, 3) != 0) continue
                if (readU32(buffer, 4) != connection) continue
                when (readU8(buffer, 2)) {
                    GscpProtocol.DATAGRAM_CONTROL_CHANNEL -> {
                        val accepted = runCatching {
                            control?.receive(buffer, length, System.currentTimeMillis()) ?: false
                        }.getOrElse { error ->
                            Log.w(TAG, "dropping a control datagram", error)
                            false
                        }
                        pumpControl()
                        if (accepted) wake.trySend(Unit)
                    }
                    GscpProtocol.DATAGRAM_VIDEO_CHANNEL -> onVideoDatagram(buffer, length)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!closed) onFailure(error)
        }
    }

    private fun onVideoDatagram(datagram: ByteArray, length: Int) {
        if (length == GscpProtocol.DATAGRAM_HEADER_SIZE) {
            videoOpened = true
            return
        }
        val packet = video.add(datagram, length)
        val loss = video.takeLoss()
        if (loss[0] != 0L || loss[1] != 0L) stats.addLoss(loss[0].toInt(), loss[1].toInt())
        if (packet == null) {
            if (video.takeIncomplete()) requestKeyFrame()
            return
        }
        val media = GscpProtocol.parseMediaHeader(packet)
        if (media.kind == GscpProtocol.KIND_SESSION) videoSession = media.session
        stats.add(media, packet.size, System.nanoTime() / 1_000)
        if (!decoded.trySend(VideoPacket(media, packet)).isSuccess) {
            // The decoder fell behind by a whole buffer; drop and resynchronise on a key frame.
            requestKeyFrame()
        }
    }

    /** Feeds the server the per-interval loss/bitrate/delay counters it needs to adapt FEC and bitrate. */
    private fun sendReport() {
        val session = videoSession
        if (session == 0) return
        val snapshot = stats.take(System.nanoTime() / 1_000)
        sendControl(
            GscpProtocol.receiverReport(
                videoSession = session,
                intervalUs = snapshot.intervalUs,
                frames = snapshot.frames,
                bytes = snapshot.bytes,
                delayMinUs = snapshot.delayMinUs,
                delayMeanUs = snapshot.delayMeanUs,
                delayMaxUs = snapshot.delayMaxUs,
                roundTripUs = 0,
                lostPackets = snapshot.lostShards,
                recoveredPackets = snapshot.rebuiltShards,
            ),
        )
    }

    private suspend fun decodeLoop() {
        try {
            for (packet in decoded) {
                if (closed) break
                if (!pipeline.consume(packet.media, packet.bytes, GscpProtocol.MEDIA_HEADER_SIZE)) {
                    requestKeyFrame()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!closed) onFailure(error)
        }
    }

    private fun pumpControl() {
        val stream = control ?: return
        while (true) {
            val frame = try {
                stream.takeFrame()
            } catch (error: IOException) {
                onFailure(error)
                return
            } ?: return
            val type = readU16(frame, 0)
            when {
                !welcome.isCompleted -> when (type) {
                    GscpProtocol.WELCOME ->
                        welcome.complete(frame.copyOfRange(FRAME_HEADER_SIZE, frame.size))
                    GscpProtocol.HANDSHAKE_ERROR -> welcome.completeExceptionally(
                        IOException(GscpProtocol.parseHandshakeError(
                            frame.copyOfRange(FRAME_HEADER_SIZE, frame.size),
                        )),
                    )
                }
                type == GscpProtocol.SERVER_GOODBYE -> onFailure(IOException("gs-server ended the session"))
                type == GscpProtocol.NOTICE -> Log.w(TAG, "gs-server notice (${frame.size - FRAME_HEADER_SIZE} bytes)")
            }
        }
    }

    private suspend fun sendLoop(datagrams: DatagramSocket) {
        var nextOpenAt = 0L
        try {
            while (!closed && currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                if (!videoOpened && now >= nextOpenAt) {
                    send(GscpProtocol.datagramHeader(GscpProtocol.DATAGRAM_VIDEO_CHANNEL, connection))
                    nextOpenAt = now + OPEN_RETRY_MILLIS
                }
                val stream = control
                var datagram: ByteArray? = null
                var wait = IDLE_WAIT_MILLIS
                if (stream != null) {
                    datagram = stream.poll(now)
                    val deadline = stream.deadline(now)
                    if (deadline != null) wait = (deadline - now).coerceIn(1, IDLE_WAIT_MILLIS)
                }
                if (!videoOpened) wait = minOf(wait, (nextOpenAt - now).coerceAtLeast(1))
                if (datagram != null) {
                    send(datagram)
                    continue
                }
                withTimeoutOrNull(wait) { wake.receive() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!closed) onFailure(error)
        }
    }

    private fun sendControl(frame: ByteArray): Boolean {
        val stream = control ?: return false
        stream.send(frame)
        wake.trySend(Unit)
        return true
    }

    private fun send(datagram: ByteArray) {
        val current = socket ?: return
        try {
            current.send(DatagramPacket(datagram, datagram.size))
        } catch (error: SocketException) {
            if (!closed) Log.w(TAG, "cannot send a UDP datagram", error)
        }
    }

    private fun requestKeyFrame() {
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestMillis < KEYFRAME_REQUEST_INTERVAL_MILLIS) return
        lastKeyframeRequestMillis = now
        sendControl(GscpProtocol.requestKeyFrame())
    }

    private val video = UdpVideoReassembler()

    private class VideoPacket(val media: GscpMediaHeader, val bytes: ByteArray)

    /** Per-report-interval counters matching the GameScrcpy `ReceiverReport` fields. */
    private class ReceiverStats {
        private val lock = Any()
        private var sinceUs = System.nanoTime() / 1_000
        private var frames = 0
        private var bytes = 0L
        private var delayMinUs = 0L
        private var delayMaxUs = 0L
        private var delaySumUs = 0L
        private var lostShards = 0L
        private var rebuiltShards = 0L

        fun add(media: GscpMediaHeader, size: Int, arrivalUs: Long) {
            synchronized(lock) {
                bytes += size
                if (media.kind == GscpProtocol.KIND_FRAME &&
                    (media.flags and GscpProtocol.FLAG_REPEATED) == 0
                ) {
                    val delayUs = arrivalUs - (media.ptsUs + media.encodeDelayUs)
                    if (frames == 0) {
                        delayMinUs = delayUs
                        delayMaxUs = delayUs
                    } else {
                        delayMinUs = minOf(delayMinUs, delayUs)
                        delayMaxUs = maxOf(delayMaxUs, delayUs)
                    }
                    delaySumUs += delayUs
                    frames++
                }
            }
        }

        fun addLoss(lost: Int, rebuilt: Int) {
            synchronized(lock) {
                lostShards += lost
                rebuiltShards += rebuilt
            }
        }

        fun take(nowUs: Long): Snapshot = synchronized(lock) {
            val snapshot = Snapshot(
                intervalUs = (nowUs - sinceUs).coerceAtLeast(0),
                frames = frames,
                bytes = bytes,
                delayMinUs = if (frames > 0) delayMinUs else 0,
                delayMeanUs = if (frames > 0) delaySumUs / frames else 0,
                delayMaxUs = if (frames > 0) delayMaxUs else 0,
                lostShards = lostShards,
                rebuiltShards = rebuiltShards,
            )
            sinceUs = nowUs
            frames = 0
            bytes = 0
            delayMinUs = 0
            delayMaxUs = 0
            delaySumUs = 0
            lostShards = 0
            rebuiltShards = 0
            snapshot
        }
    }

    private data class Snapshot(
        val intervalUs: Long,
        val frames: Int,
        val bytes: Long,
        val delayMinUs: Long,
        val delayMeanUs: Long,
        val delayMaxUs: Long,
        val lostShards: Long,
        val rebuiltShards: Long,
    )

    private companion object {
        const val TAG = "GscpUdpSession"
        const val FRAME_HEADER_SIZE = 6
        const val RECEIVE_BUFFER_BYTES = 4 * 1024 * 1024
        const val HANDSHAKE_RETRY_MILLIS = 250
        const val HANDSHAKE_TIMEOUT_NANOS = 5_000_000_000L
        const val HANDSHAKE_RETRY_NANOS = 250_000_000L
        const val WELCOME_TIMEOUT_MILLIS = 15_000L
        const val VIDEO_OPEN_TIMEOUT_MILLIS = 10_000L
        const val VIDEO_OPEN_POLL_MILLIS = 10L
        const val OPEN_RETRY_MILLIS = 250L
        const val IDLE_WAIT_MILLIS = 100L
        const val HEARTBEAT_INTERVAL_MILLIS = 2_000L
        const val KEYFRAME_REQUEST_INTERVAL_MILLIS = 750L
        const val REPORT_INTERVAL_MILLIS = 200L

        fun normalize(value: Int, extent: Int): Int =
            (value.coerceIn(0, extent - 1).toLong() * 0xFFFF / (extent - 1).coerceAtLeast(1)).toInt()
    }
}

/**
 * Client side of the GSCP/1 reliable stream carried by UDP channel 0: cumulative plus selective
 * acknowledgements, retransmission and in-order delivery of control frames.
 */
internal class UdpReliableControl(
    private val token: ByteArray,
    private val connection: Long,
) {
    private class Seg(val seq: Long, val bytes: ByteArray) {
        var firstSentMs = -1L
        var lastSentMs = -1L
        var lastTransmission = 0L
        var acked = false
        var lost = false
        var resent = false
    }

    private val lock = Any()
    private val outgoing = ArrayList<Seg?>()
    private var head = 0
    private var base = 0L
    private var sentEnd = 0L
    private var nextSeq = 0L
    private var counter = 0L
    private var transmissions = 0L
    private var backoff = 0

    private var ack = 0L
    private val held = arrayOfNulls<ByteArray>(WINDOW + 1)
    private var readBuffer = ByteArray(16 * 1024)
    private var readStart = 0
    private var readEnd = 0
    private var ackDue = false
    private var ackDueAt = 0L
    private var highestCounter = 0L
    private var seenCounters = 0L

    fun send(frame: ByteArray) {
        synchronized(lock) {
            var offset = 0
            while (offset < frame.size) {
                val size = minOf(MAX_SEGMENT, frame.size - offset)
                outgoing.add(Seg(nextSeq++, frame.copyOfRange(offset, offset + size)))
                offset += size
            }
        }
    }

    fun receive(data: ByteArray, length: Int, nowMs: Long): Boolean = synchronized(lock) {
        if (length < OVERHEAD) return@synchronized false
        val tagAt = length - GscpProtocol.DATAGRAM_CONTROL_TAG_SIZE
        val expected = GscpProtocol.udpControlTag(token, data, tagAt)
        var difference = 0
        for (i in 0 until GscpProtocol.DATAGRAM_CONTROL_TAG_SIZE) {
            difference = difference or (expected[i].toInt() xor data[tagAt + i].toInt())
        }
        if (difference != 0) return@synchronized false
        val datagramCounter = readU64(data, 8)
        if (datagramCounter == 0L) return@synchronized false
        if (!acceptCounter(datagramCounter)) return@synchronized false

        val blockAck = readU32(data, 16)
        val selective = readU32(data, 20)
        val count = readU8(data, 24)
        var cursor = 25
        for (i in 0 until count) {
            if (cursor + SEGMENT_HEADER > tagAt) return@synchronized false
            val size = readU16(data, cursor + 4)
            if (size == 0 || cursor + SEGMENT_HEADER + size > tagAt) return@synchronized false
            cursor += SEGMENT_HEADER + size
        }
        if (cursor != tagAt) return@synchronized false
        if (!acknowledge(blockAck, selective)) return@synchronized false
        if (count == 0) return@synchronized true

        var fresh = false
        var at = 25
        for (i in 0 until count) {
            val seq = readU32(data, at)
            val size = readU16(data, at + 4)
            fresh = take(seq, data, at + SEGMENT_HEADER, size) || fresh
            at += SEGMENT_HEADER + size
        }
        var gap = false
        var index = 1
        while (index <= WINDOW && !gap) {
            gap = held[index] != null
            index++
        }
        if (gap || !fresh) {
            ackDue = true
            ackDueAt = nowMs
        } else if (!ackDue) {
            ackDue = true
            ackDueAt = nowMs + ACK_DELAY_MS
        }
        true
    }

    fun takeFrame(): ByteArray? = synchronized(lock) {
        if (readEnd - readStart < FRAME_HEADER_SIZE) return@synchronized null
        val length = readU32(readBuffer, readStart + 2)
        if (length < 0 || length > MAX_FRAME_SIZE) throw IOException("GSCP frame is too large: $length bytes")
        val total = FRAME_HEADER_SIZE + length.toInt()
        if (readEnd - readStart < total) return@synchronized null
        readBuffer.copyOfRange(readStart, readStart + total).also { consume(total) }
    }

    fun poll(nowMs: Long): ByteArray? = synchronized(lock) {
        val oldest = oldestUnacked()
        if (oldest != null && nowMs - oldest.lastSentMs >= retransmissionTimeout()) {
            oldest.lost = true
            oldest.resent = true
            backoff = minOf(backoff + 1, MAX_BACKOFF)
        }
        var room = MAX_DATAGRAM - OVERHEAD
        val chosen = ArrayList<Int>()
        val sent = sentCount()
        for (i in 0 until sent) {
            val segment = at(i)
            if (segment.lost && !segment.acked && fits(segment, room, chosen.size)) {
                chosen.add(i)
                room -= SEGMENT_HEADER + segment.bytes.size
            }
        }
        var fresh = 0
        var i = sent
        while (i < size()) {
            val segment = at(i)
            if (segment.seq - base >= WINDOW || !fits(segment, room, chosen.size)) break
            chosen.add(i)
            room -= SEGMENT_HEADER + segment.bytes.size
            fresh++
            i++
        }
        if (fresh != 0) {
            var riders = 0
            var index = sent - 1
            while (index >= 0 && riders < PIGGYBACK) {
                val segment = at(index)
                if (!segment.acked && !segment.lost && fits(segment, room, chosen.size)) {
                    chosen.add(index)
                    room -= SEGMENT_HEADER + segment.bytes.size
                    riders++
                }
                index--
            }
        }
        if (chosen.isEmpty() && !(ackDue && nowMs >= ackDueAt)) return@synchronized null
        chosen.sortBy { at(it).seq }

        val output = ByteArray(MAX_DATAGRAM)
        GscpProtocol.writeDatagramHeader(output, 0, GscpProtocol.DATAGRAM_CONTROL_CHANNEL, connection)
        writeU64(output, 8, ++counter)
        writeU32(output, 16, ack)
        writeU32(output, 20, sackBits())
        output[24] = chosen.size.toByte()
        var atByte = 25
        val transmission = ++transmissions
        for (index in chosen) {
            val segment = at(index)
            writeU32(output, atByte, segment.seq)
            writeU16(output, atByte + 4, segment.bytes.size)
            System.arraycopy(segment.bytes, 0, output, atByte + SEGMENT_HEADER, segment.bytes.size)
            atByte += SEGMENT_HEADER + segment.bytes.size
            if (segment.firstSentMs < 0) {
                segment.firstSentMs = nowMs
                sentEnd = maxOf(sentEnd, segment.seq + 1)
            }
            segment.lastSentMs = nowMs
            segment.lastTransmission = transmission
            segment.lost = false
        }
        ackDue = false
        val tag = GscpProtocol.udpControlTag(token, output, atByte)
        System.arraycopy(tag, 0, output, atByte, tag.size)
        output.copyOf(atByte + tag.size)
    }

    fun deadline(nowMs: Long): Long? = synchronized(lock) {
        if (sendable()) return@synchronized nowMs
        var next = Long.MAX_VALUE
        if (ackDue) next = minOf(next, ackDueAt)
        val oldest = oldestUnacked()
        if (oldest != null) next = minOf(next, oldest.lastSentMs + retransmissionTimeout())
        if (next == Long.MAX_VALUE) null else next
    }

    private fun acceptCounter(value: Long): Boolean {
        if (value > highestCounter) {
            val shift = value - highestCounter
            seenCounters = if (shift >= 64) 0 else seenCounters shl shift.toInt()
            seenCounters = seenCounters or 1
            highestCounter = value
            return true
        }
        val age = highestCounter - value
        if (age >= 64 || ((seenCounters ushr age.toInt()) and 1L) != 0L) return false
        seenCounters = seenCounters or (1L shl age.toInt())
        return true
    }

    private fun acknowledge(cumulative: Long, selective: Long): Boolean {
        if (cumulative > sentEnd) return false
        if (selective != 0L &&
            cumulative + 1 + (63 - java.lang.Long.numberOfLeadingZeros(selective)) >= sentEnd
        ) {
            return false
        }
        val sent = sentCount()
        var newest: Seg? = null
        var newestTransmission = 0L
        for (i in 0 until sent) {
            val segment = at(i)
            if (segment.acked) continue
            var covered = segment.seq < cumulative
            if (!covered && segment.seq > cumulative && segment.seq - cumulative - 1 < 32) {
                val bit = (segment.seq - cumulative - 1).toInt()
                covered = ((selective ushr bit) and 1L) != 0L
            }
            if (!covered) continue
            segment.acked = true
            segment.lost = false
            if (newest == null || segment.seq > newest.seq) newest = segment
            newestTransmission = maxOf(newestTransmission, segment.lastTransmission)
        }
        for (i in 0 until sent) {
            val segment = at(i)
            if (!segment.acked && !segment.lost && segment.lastTransmission < newestTransmission) {
                segment.lost = true
                segment.resent = true
            }
        }
        if (cumulative > base) {
            while (head < outgoing.size && (outgoing[head]?.seq ?: Long.MAX_VALUE) < cumulative) {
                outgoing[head] = null
                head++
            }
            if (head > 1024 && 2 * head > outgoing.size) {
                outgoing.subList(0, head).clear()
                head = 0
            }
            base = cumulative
            backoff = 0
        }
        return true
    }

    private fun take(seq: Long, data: ByteArray, offset: Int, length: Int): Boolean {
        if (seq < ack) return false
        val distance = seq - ack
        if (distance > WINDOW) return false
        val index = distance.toInt()
        if (held[index] != null) return false
        held[index] = data.copyOfRange(offset, offset + length)
        while (held[0] != null) {
            append(held[0]!!)
            System.arraycopy(held, 1, held, 0, WINDOW)
            held[WINDOW] = null
            ack++
        }
        return true
    }

    private fun append(bytes: ByteArray) {
        if (readEnd + bytes.size > readBuffer.size) {
            val kept = readEnd - readStart
            val target = if (kept + bytes.size > readBuffer.size) {
                ByteArray(maxOf(2 * readBuffer.size, kept + bytes.size))
            } else {
                readBuffer
            }
            System.arraycopy(readBuffer, readStart, target, 0, kept)
            readBuffer = target
            readStart = 0
            readEnd = kept
        }
        System.arraycopy(bytes, 0, readBuffer, readEnd, bytes.size)
        readEnd += bytes.size
    }

    private fun consume(count: Int) {
        readStart += minOf(count, readEnd - readStart)
        if (readStart == readEnd) {
            readStart = 0
            readEnd = 0
        }
    }

    private fun size(): Int = outgoing.size - head

    private fun at(index: Int): Seg = outgoing[head + index]!!

    private fun sentCount(): Int = (sentEnd - base).toInt()

    private fun fits(segment: Seg, room: Int, count: Int): Boolean =
        count < 255 && SEGMENT_HEADER + segment.bytes.size <= room

    private fun oldestUnacked(): Seg? {
        val sent = sentCount()
        for (i in 0 until sent) {
            val segment = at(i)
            if (!segment.acked && !segment.lost) return segment
        }
        return null
    }

    private fun sendable(): Boolean {
        val sent = sentCount()
        for (i in 0 until sent) {
            if (at(i).lost && !at(i).acked) return true
        }
        return sent < size() && at(sent).seq - base < WINDOW
    }

    private fun retransmissionTimeout(): Long {
        var timeout = INITIAL_RTO_MS
        var i = 0
        while (i < backoff && timeout < MAX_RTO_MS) {
            timeout *= 2
            i++
        }
        return timeout.coerceIn(MIN_RTO_MS, MAX_RTO_MS)
    }

    private fun sackBits(): Long {
        var bits = 0L
        for (i in 0 until WINDOW) {
            if (held[i + 1] != null) bits = bits or (1L shl i)
        }
        return bits
    }

    private companion object {
        const val WINDOW = 32
        const val MAX_DATAGRAM = 1200
        const val SEGMENT_HEADER = 6
        const val OVERHEAD = 8 + 8 + 9 + GscpProtocol.DATAGRAM_CONTROL_TAG_SIZE
        const val MAX_SEGMENT = MAX_DATAGRAM - OVERHEAD - SEGMENT_HEADER
        const val PIGGYBACK = 3
        const val ACK_DELAY_MS = 5L
        const val INITIAL_RTO_MS = 80L
        const val MIN_RTO_MS = 20L
        const val MAX_RTO_MS = 1_000L
        const val MAX_BACKOFF = 6
        const val FRAME_HEADER_SIZE = 6
        const val MAX_FRAME_SIZE = 256L * 1024
    }
}

/**
 * Reassembles the video shards of one packet (SPEC 10.5) and recovers lost data shards with the
 * Reed-Solomon parity of each group. Only a group that still misses more than `m` shards fails;
 * the caller then asks for a key frame.
 */
internal class UdpVideoReassembler {
    private class Group(val k: Int, val m: Int, shardSize: Int) {
        val shards = Array(k + m) { ByteArray(shardSize) }
        val present = BooleanArray(k + m)
        var received = 0
        var done = false
        var failed = false
    }

    private var packetNumber = -1L
    private var lastCompleted = -1L
    private var packetSize = 0
    private var shardSize = 0
    private var dataCount = 0
    private var groups = arrayOfNulls<Group>(0)
    private var groupsDone = 0
    private var failed = false
    private var incomplete = false
    private var lostShards = 0
    private var rebuiltShards = 0

    fun takeIncomplete(): Boolean {
        val value = incomplete
        incomplete = false
        return value
    }

    /** Returns [lost, rebuilt] data shard counts since the previous call, for the receiver report. */
    fun takeLoss(): LongArray {
        val value = longArrayOf(lostShards.toLong(), rebuiltShards.toLong())
        lostShards = 0
        rebuiltShards = 0
        return value
    }

    fun add(datagram: ByteArray, length: Int): ByteArray? {
        if (length < GscpProtocol.DATAGRAM_HEADER_SIZE + SHARD_HEADER_SIZE) return null
        val at = GscpProtocol.DATAGRAM_HEADER_SIZE
        val number = readU32(datagram, at)
        val totalSize = readU32(datagram, at + 4)
        val size = readU16(datagram, at + 8)
        val group = readU16(datagram, at + 10)
        val index = readU8(datagram, at + 12)
        val k = readU8(datagram, at + 13)
        val m = readU8(datagram, at + 14)
        if (readU8(datagram, at + 15) != 0) return null
        if (totalSize < GscpProtocol.MEDIA_HEADER_SIZE || totalSize > MAX_PACKET_SIZE) return null
        if (size <= 0 || size > MAX_SHARD_SIZE) return null
        if (k < 1 || k > SHARDS_PER_GROUP || m < 0 || k + m > MAX_SHARDS) return null
        val count = ((totalSize + size - 1) / size).toInt()
        val groupCount = (count + SHARDS_PER_GROUP - 1) / SHARDS_PER_GROUP
        if (group >= groupCount) return null
        val first = group.toLong() * SHARDS_PER_GROUP
        if (k != minOf(SHARDS_PER_GROUP, count - first.toInt())) return null
        if (index >= k + m) return null

        val wireSize = length - at - SHARD_HEADER_SIZE
        if (index < k) {
            val global = first + index
            val expected = minOf(size.toLong(), totalSize - global * size).toInt()
            if (wireSize != expected) return null
        } else if (wireSize != size) {
            return null
        }

        if (packetNumber < 0) {
            if (number <= lastCompleted) return null
        } else if (number != packetNumber) {
            if (number < packetNumber) return null
            abandon()
        }
        if (number != packetNumber) start(number, totalSize.toInt(), size, count, groupCount)
        if (failed) return null

        val slot = groups[group]
        val target = if (slot == null) {
            Group(k, m, shardSize).also { groups[group] = it }
        } else {
            if (slot.k != k || slot.m != m) return null
            slot
        }
        if (target.done || target.present[index]) return null
        System.arraycopy(datagram, at + SHARD_HEADER_SIZE, target.shards[index], 0, wireSize)
        target.present[index] = true
        target.received++
        if (target.received < target.k) return null

        settle(target)
        if (target.failed) {
            failed = true
            incomplete = true
            return null
        }
        groupsDone++
        if (groupsDone < groups.size) return null

        val result = assemble()
        lastCompleted = packetNumber
        packetNumber = -1
        groups = arrayOfNulls(0)
        incomplete = false
        return result
    }

    private fun start(number: Long, size: Int, shard: Int, count: Int, groupCount: Int) {
        packetNumber = number
        packetSize = size
        shardSize = shard
        dataCount = count
        groups = arrayOfNulls(groupCount)
        groupsDone = 0
        failed = false
    }

    private fun abandon() {
        for (g in groups.indices) {
            val group = groups[g]
            if (group == null) {
                val first = g * SHARDS_PER_GROUP
                val countInGroup = minOf(SHARDS_PER_GROUP, dataCount - first)
                if (countInGroup > 0) lostShards += countInGroup
            } else if (!group.done) {
                lostShards += group.k + group.m - group.received
            }
        }
        incomplete = true
    }

    private fun settle(group: Group) {
        var missing = 0
        for (i in 0 until group.k) {
            if (!group.present[i]) missing++
        }
        if (missing > 0) {
            if (ReedSolomon(group.k, group.m).reconstruct(group.shards, group.present, shardSize)) {
                rebuiltShards += missing
            } else {
                group.failed = true
                lostShards += group.k + group.m - group.received
            }
        }
        group.done = true
    }

    private fun assemble(): ByteArray {
        val output = ByteArray(packetSize)
        for (g in groups.indices) {
            val group = groups[g] ?: continue
            for (i in 0 until group.k) {
                val global = g * SHARDS_PER_GROUP + i
                if (global >= dataCount) break
                val offset = global * shardSize
                val copy = minOf(shardSize, packetSize - offset)
                System.arraycopy(group.shards[i], 0, output, offset, copy)
            }
        }
        return output
    }

    private companion object {
        const val SHARD_HEADER_SIZE = 16
        const val SHARDS_PER_GROUP = 64
        const val MAX_SHARDS = 256
        const val MAX_SHARD_SIZE = 1200 - GscpProtocol.DATAGRAM_HEADER_SIZE - SHARD_HEADER_SIZE
        const val MAX_PACKET_SIZE = (16L shl 20) + 20
    }
}

private fun readU8(data: ByteArray, offset: Int): Int = data[offset].toInt() and 0xFF

private fun readU16(data: ByteArray, offset: Int): Int =
    (readU8(data, offset) shl 8) or readU8(data, offset + 1)

private fun readU32(data: ByteArray, offset: Int): Long =
    (readU16(data, offset).toLong() shl 16) or readU16(data, offset + 2).toLong()

private fun readU64(data: ByteArray, offset: Int): Long =
    (readU32(data, offset) shl 32) or readU32(data, offset + 4)

private fun writeU16(data: ByteArray, offset: Int, value: Int) {
    data[offset] = (value ushr 8).toByte()
    data[offset + 1] = value.toByte()
}

private fun writeU32(data: ByteArray, offset: Int, value: Long) {
    data[offset] = (value ushr 24).toByte()
    data[offset + 1] = (value ushr 16).toByte()
    data[offset + 2] = (value ushr 8).toByte()
    data[offset + 3] = value.toByte()
}

private fun writeU64(data: ByteArray, offset: Int, value: Long) {
    writeU32(data, offset, value ushr 32)
    writeU32(data, offset + 4, value)
}
