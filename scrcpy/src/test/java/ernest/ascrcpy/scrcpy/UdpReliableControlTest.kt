package ernest.ascrcpy.scrcpy

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Wire-level checks against the Golden vectors published by the GameScrcpy project
// (protocol/vectors/direct/*.json).
class UdpReliableControlTest {

    private val token = hex("000102030405060708090a0b0c0d0e0f")
    private val connection = 0x12345678L

    @Test
    fun roundTripsAControlFrame() {
        val sender = UdpReliableControl(token, connection)
        val receiver = UdpReliableControl(token, connection)
        val frame = GscpProtocol.frame(GscpProtocol.PING, byteArrayOf(0x0a, 0x0b, 0x0c, 0x0d))

        sender.send(frame)
        val datagram = checkNotNull(sender.poll(1_000))
        assertTrue(receiver.receive(datagram, datagram.size, 1_000))
        assertArrayEquals(frame, checkNotNull(receiver.takeFrame()))

        val ack = checkNotNull(receiver.poll(1_005))
        assertTrue(sender.receive(ack, ack.size, 1_005))
        assertNull(sender.poll(1_005))
        assertNull(sender.deadline(1_005))
    }

    @Test
    fun rejectsATamperedDatagram() {
        val sender = UdpReliableControl(token, connection)
        sender.send(GscpProtocol.ping(1, 2))
        val datagram = checkNotNull(sender.poll(0))
        datagram[datagram.size - 1] = (datagram[datagram.size - 1].toInt() xor 0x01).toByte()
        val receiver = UdpReliableControl(token, connection)
        assertFalse(receiver.receive(datagram, datagram.size, 0))
    }

    @Test
    fun retransmitsWhenTheAcknowledgementIsLate() {
        val sender = UdpReliableControl(token, connection)
        val receiver = UdpReliableControl(token, connection)
        val frame = GscpProtocol.ping(1, 2)
        sender.send(frame)
        val first = checkNotNull(sender.poll(0))
        assertNull(sender.poll(0))
        assertTrue(receiver.receive(first, first.size, 0))
        val retransmission = checkNotNull(sender.poll(200))
        assertTrue(receiver.receive(retransmission, retransmission.size, 200))
        assertArrayEquals(frame, checkNotNull(receiver.takeFrame()))
    }

    @Test
    fun reassemblesVideoShardsOutOfOrder() {
        val packet = hex(
            "0200000100000000000fc47500000dac0000001e161d242b323940474e555c636a71787f868d949b" +
                "a2a9b0b7bec5ccd3dae1",
        )
        val shards = listOf(
            hex("4753010012345678000000010000003200140000000300000200000100000000000fc47500000dac0000001e"),
            hex("475301001234567800000001000000320014000001030000161d242b323940474e555c636a71787f868d949b"),
            hex("475301001234567800000001000000320014000002030000a2a9b0b7bec5ccd3dae1"),
        )
        val reassembler = UdpVideoReassembler()
        assertNull(reassembler.add(shards[0], shards[0].size))
        assertNull(reassembler.add(shards[2], shards[2].size))
        val assembled = reassembler.add(shards[1], shards[1].size)
        assertEquals(packet.toHex(), assembled?.toHex())
        assertFalse(reassembler.takeIncomplete())
    }

    @Test
    fun flagsAnIncompletePacketWhenTheNextOneStarts() {
        val first = hex(
            "4753010012345678000000010000003200140000000300000200000100000000000fc47500000dac0000001e",
        )
        val next = first.copyOf()
        next[11] = 2 // the next packet number
        val reassembler = UdpVideoReassembler()
        assertNull(reassembler.add(first, first.size))
        assertNull(reassembler.add(next, next.size))
        assertTrue(reassembler.takeIncomplete())
    }

    @Test
    fun reedSolomonRecoversErasures() {
        val k = 6
        val m = 3
        val length = 32
        val shards = Array(k + m) { index ->
            ByteArray(length) { at -> (at * 37 + index * 11).toByte() }
        }
        val code = ReedSolomon(k, m)
        code.encode(shards, length)
        val original = shards.take(k).map { it.copyOf() }

        // Two data shards and one parity shard are lost; two parity shards remain usable.
        val present = BooleanArray(k + m) { true }
        present[1] = false
        present[4] = false
        present[k + 1] = false
        for (i in 0 until k + m) {
            if (!present[i]) shards[i].fill(0)
        }
        assertTrue(code.reconstruct(shards, present, length))
        for (d in 0 until k) {
            assertArrayEquals(original[d], shards[d])
        }
    }

    @Test
    fun reedSolomonRejectsTooManyErasures() {
        val k = 3
        val m = 1
        val length = 16
        val shards = Array(k + m) { index -> ByteArray(length) { at -> (at + index).toByte() } }
        ReedSolomon(k, m).encode(shards, length)
        val present = BooleanArray(k + m) { true }
        present[0] = false
        present[1] = false
        assertFalse(ReedSolomon(k, m).reconstruct(shards, present, length))
    }

    @Test
    fun reassemblerRecoversAMissingShardWithParity() {
        val packet = ByteArray(40) { index -> (index * 7 + 3).toByte() }
        val shardSize = 16
        val count = (packet.size + shardSize - 1) / shardSize
        val k = count
        val m = 1
        val shards = Array(k + m) { ByteArray(shardSize) }
        for (i in 0 until count) {
            val offset = i * shardSize
            System.arraycopy(packet, offset, shards[i], 0, minOf(shardSize, packet.size - offset))
        }
        ReedSolomon(k, m).encode(shards, shardSize)

        val datagrams = Array(k + m) { index ->
            val wire = if (index < k) minOf(shardSize, packet.size - index * shardSize) else shardSize
            ByteBuffer.allocate(8 + 16 + wire).order(ByteOrder.BIG_ENDIAN)
                .putShort(0x4753)
                .put(1)
                .put(0)
                .putInt(0x12345678)
                .putInt(0)
                .putInt(packet.size)
                .putShort(shardSize.toShort())
                .putShort(0)
                .put(index.toByte())
                .put(k.toByte())
                .put(m.toByte())
                .put(0)
                .put(shards[index], 0, wire)
                .array()
        }

        val reassembler = UdpVideoReassembler()
        assertNull(reassembler.add(datagrams[0], datagrams[0].size))
        assertNull(reassembler.add(datagrams[2], datagrams[2].size))
        val assembled = reassembler.add(datagrams[3], datagrams[3].size)
        assertEquals(packet.toHex(), assembled?.toHex())
    }
}

private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { index ->
    text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
