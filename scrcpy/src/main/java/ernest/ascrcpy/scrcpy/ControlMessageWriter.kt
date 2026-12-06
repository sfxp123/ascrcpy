package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ControlMessageWriter(private val writeMessage: suspend (ByteArray) -> Unit) {
    /** ADB-tunnel transport: control messages go through an [AdbChannel]. */
    constructor(channel: AdbChannel) : this({ message -> channel.write(message) })

    suspend fun injectTouch(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        screenSize: VideoSize,
        pressure: Float,
    ) {
        val fixedPressure = (pressure.coerceIn(0f, 1f) * 0xFFFF).toInt()
        val message = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_TOUCH)
            .put(action.toByte())
            .putLong(pointerId)
            .putInt(x.coerceIn(0, screenSize.width - 1))
            .putInt(y.coerceIn(0, screenSize.height - 1))
            .putShort(screenSize.width.coerceAtMost(0xFFFF).toShort())
            .putShort(screenSize.height.coerceAtMost(0xFFFF).toShort())
            .putShort(fixedPressure.toShort())
            .putInt(0)
            .putInt(0)
            .array()
        writeMessage(message)
    }

    suspend fun injectKey(action: Int, keyCode: Int, repeat: Int = 0, metaState: Int = 0) {
        val message = ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_KEYCODE)
            .put(action.toByte())
            .putInt(keyCode)
            .putInt(repeat)
            .putInt(metaState)
            .array()
        writeMessage(message)
    }

    /** scrcpy `TYPE_SET_DISPLAY_POWER`: turns the target display on or off while mirroring. */
    suspend fun setDisplayPower(on: Boolean) {
        writeMessage(byteArrayOf(TYPE_SET_DISPLAY_POWER, if (on) 1 else 0))
    }

    /** scrcpy `TYPE_RESET_VIDEO` (PLI): asks the encoder for an immediate key frame after packet loss. */
    suspend fun requestKeyframe() {
        writeMessage(byteArrayOf(TYPE_RESET_VIDEO))
    }

    /**
     * `scrcpy-py-ddlx` `TYPE_RECEIVER_REPORT`: periodic link statistics used by the server to adapt
     * the encoder bit rate and to recover from congestion.
     */
    suspend fun sendReceiverReport(
        intervalMs: Int,
        received: Int,
        lost: Int,
        bytes: Int,
        queueDelayMs: Int,
    ) {
        val message = ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_RECEIVER_REPORT)
            .putInt(intervalMs)
            .putInt(received)
            .putInt(lost)
            .putInt(bytes)
            .putInt(queueDelayMs)
            .array()
        writeMessage(message)
    }

    private companion object {
        const val TYPE_INJECT_KEYCODE: Byte = 0
        const val TYPE_INJECT_TOUCH: Byte = 2
        const val TYPE_SET_DISPLAY_POWER: Byte = 10
        const val TYPE_RESET_VIDEO: Byte = 17
        const val TYPE_RECEIVER_REPORT: Byte = 27
    }
}
