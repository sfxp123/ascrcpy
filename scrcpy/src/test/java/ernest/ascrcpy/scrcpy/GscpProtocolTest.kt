package ernest.ascrcpy.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Test

// Wire-level checks against the golden vectors published by the GameScrcpy project
// (protocol/vectors, one JSON file per message family).
class GscpProtocolTest {

    @Test
    fun clientHelloMatchesGoldenVector() {
        val proof = hex("a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf")
        val encoded = GscpProtocol.clientHelloPayload(1, "2.0.0", proof)
        assertEquals(
            "000200000028000105322e302e30" +
                "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf",
            encoded.toHex(),
        )
    }

    @Test
    fun channelOpenMatchesGoldenVector() {
        val proof = hex("101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f")
        assertEquals(
            "00050000002101101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f",
            GscpProtocol.channelOpenPayload(1, proof).toHex(),
        )
    }

    @Test
    fun touchFrameMatchesGoldenVector() {
        assertEquals(
            "01010000000b000101000080008000ffff",
            GscpProtocol.touchFrame(
                session = 1,
                action = 0,
                pointerId = 0,
                x = 32768,
                y = 32768,
                pressure = 65535,
            ).toHex(),
        )
    }

    @Test
    fun configureVideoMatchesGoldenVector() {
        val config = ScrcpyConfig(maxSize = 1920, videoBitRate = 8_000_000, maxFps = 60)
        assertEquals(
            "02010000001f0000000000000000000000010780003c007a1200" +
                "0000000000000000000000",
            GscpProtocol.configureVideo(config).toHex(),
        )
    }

    @Test
    fun serverHelloIsParsed() {
        val nonce = GscpProtocol.parseServerHello(
            hex("475343500002000102030405060708090a0b0c0d0e0f"),
        )
        assertEquals("000102030405060708090a0b0c0d0e0f", nonce.toHex())
    }

    @Test
    fun welcomeIsParsed() {
        val frame = hex(
            "80030000007005322e302e30065869616f6d690a32333034395241443843023134" +
                "00220863613431313839300100000000043809600001b80001d4c0000000" +
                "6e0000000002011263322e7174692e6176632e656e636f6465720102136332" +
                "2e7174692e686576632e656e636f6465720100000001ff00",
        )
        val welcome = GscpProtocol.parseWelcome(frame.copyOfRange(6, frame.size))
        assertEquals("2.0.0", welcome.serverVersion)
        assertEquals("23049RAD8C", welcome.model)
        assertEquals("ca411890", welcome.serialNo)
        assertEquals(34, welcome.sdkInt)
        assertEquals(511L, welcome.capabilities)
    }

    @Test
    fun mediaSessionIsParsed() {
        val packet = hex(
            "000000010000000000000000000000000000001601043809600000000004380960000000000000000000",
        )
        val header = GscpProtocol.parseMediaHeader(packet.copyOfRange(0, 20))
        assertEquals(GscpProtocol.KIND_SESSION, header.kind)
        assertEquals(1, header.session)
        assertEquals(22, header.size)
        assertEquals(0L, header.ptsUs)

        val session = GscpProtocol.parseVideoSession(packet.copyOfRange(20, packet.size))
        assertEquals(GscpProtocol.CODEC_H264, session.codec)
        assertEquals(1080, session.width)
        assertEquals(2400, session.height)
    }

    @Test
    fun udpHelloProofMatchesGoldenVector() {
        val token = hex("000102030405060708090a0b0c0d0e0f")
        val nonce = hex("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf")
        assertEquals(
            "4ba916f52bb432fe4a3af648934ce66a86e3b8f5358b144e94ba95a393c8b020",
            GscpProtocol.udpHelloProof(token, nonce).toHex(),
        )
        // The tunnel handshake keeps its own proof context.
        assertEquals(
            "b1762d3d3d13c635d0345a379f56c6971c91053445c73caac20e2f0abb22072f",
            GscpProtocol.helloProof(token, nonce).toHex(),
        )
    }

    @Test
    fun udpHandshakeDatagramsMatchGoldenVectors() {
        val token = hex("000102030405060708090a0b0c0d0e0f")
        val nonce = hex("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf")
        val knock = GscpProtocol.datagramHeader(GscpProtocol.DATAGRAM_HANDSHAKE_CHANNEL, 0)
        assertEquals("47530f0000000000", knock.toHex())
        assertEquals(
            "47530f0000000000" +
                "000200000028000205322e302e30" +
                "4ba916f52bb432fe4a3af648934ce66a86e3b8f5358b144e94ba95a393c8b020",
            (knock + GscpProtocol.clientHelloUdp(token, nonce, "2.0.0")).toHex(),
        )
        assertEquals("47530100deadbeef", GscpProtocol.datagramHeader(1, 0xdeadbeefL).toHex())
    }

    @Test
    fun udpControlTagMatchesGoldenVector() {
        val token = hex("000102030405060708090a0b0c0d0e0f")
        val body = hex("475300001234567800000000000000010000000000000000010000000000080401000000000000")
        assertEquals(
            "562175a863fb87d1d11a215b5ab0721e",
            GscpProtocol.udpControlTag(token, body, body.size).toHex(),
        )
    }
}

private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { index ->
    text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
