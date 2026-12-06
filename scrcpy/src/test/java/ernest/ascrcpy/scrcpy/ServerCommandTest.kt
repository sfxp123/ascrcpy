package ernest.ascrcpy.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerCommandTest {
    @Test fun pinsTheBundledServerVersionAndPath() {
        val command = buildServerCommand(ScrcpyConfig(), 0x1a2b3c4d)
        assertTrue(command.startsWith(
            "CLASSPATH=/data/local/tmp/ascrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.0.1 "))
        assertTrue(command.contains("scid=1a2b3c4d tunnel_forward=true"))
    }

    @Test fun keepsTheOptionsTheClientParses() {
        val command = buildServerCommand(ScrcpyConfig(), 1)
        assertTrue(command.contains("audio=false video_codec=h264"))
        assertTrue(command.endsWith("send_device_meta=false send_dummy_byte=false cleanup=false"))
        // turnScreenOff is a control message, not a server option.
        assertFalse(command.contains("turn_screen_off"))
        assertFalse(command.contains("new_display"))
    }

    @Test fun carriesResolutionBitrateAndFps() {
        val command = buildServerCommand(ScrcpyConfig(maxSize = 1280, videoBitRate = 4_000_000, maxFps = 30), 1)
        assertTrue(command.contains("max_size=1280"))
        assertTrue(command.contains("video_bit_rate=4000000"))
        assertTrue(command.contains("max_fps=30"))
    }

    @Test fun unlimitedResolutionIsEncodedAsZero() {
        assertTrue(buildServerCommand(ScrcpyConfig(maxSize = 0), 1).contains("max_size=0"))
    }

    @Test fun turnScreenOffDoesNotAlterTheServerCommand() {
        assertEquals(
            buildServerCommand(ScrcpyConfig(), 7),
            buildServerCommand(ScrcpyConfig(turnScreenOff = true), 7),
        )
    }

    @Test fun udpCommandStartsTheNetworkTransport() {
        val command = buildUdpServerCommand(ScrcpyConfig())
        assertTrue(command.startsWith(
            "CLASSPATH=/data/local/tmp/ascrcpy-udp-server.apk app_process / com.genymobile.scrcpy.Server 3.3.4 "))
        assertTrue(command.contains("control_port=27184"))
        assertTrue(command.contains("video_port=27185"))
        assertTrue(command.contains("file_port=27187"))
        assertTrue(command.contains("discovery_port=27183"))
        assertTrue(command.contains("stay_alive=true"))
        assertTrue(command.contains("send_device_meta=true send_dummy_byte=true"))
        assertFalse(command.contains("tunnel_forward=true"))
    }

    @Test fun gscpCommandUsesTheNativeUdpTransport() {
        val command = buildGscpServerCommand("gamescrcpy_test")
        assertTrue(command.contains("CLASSPATH=/data/local/tmp/ascrcpy-gs-server.apk"))
        assertTrue(command.contains("socket=gamescrcpy_test transport=udp udpPort=0"))
    }
}
