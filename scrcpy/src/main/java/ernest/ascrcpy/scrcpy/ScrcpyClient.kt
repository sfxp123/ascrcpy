package ernest.ascrcpy.scrcpy

import android.util.Log
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Collections
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class ScrcpyClient(private val adb: AdbClient) : Closeable {
    private val mutableState = MutableStateFlow<ScrcpyState>(ScrcpyState.Idle)
    val state: StateFlow<ScrcpyState> = mutableState.asStateFlow()

    private var scope: CoroutineScope? = null
    private var videoChannel: AdbChannel? = null
    private var controlChannel: AdbChannel? = null
    private var videoJob: Job? = null
    private var serverJob: Job? = null
    @Volatile private var serverChannel: AdbChannel? = null
    private var controller: ControlMessageWriter? = null
    @Volatile private var sessionGeneration = 0L

    // Network transport (scrcpy-py-ddlx): UDP video + TCP control instead of ADB tunnels.
    private var udpSocket: DatagramSocket? = null
    private var udpControlSocket: Socket? = null
    private var fileServer: ServerSocket? = null
    private var fileAcceptJob: Job? = null
    private val fileChannels = Collections.synchronizedList(mutableListOf<Socket>())
    @Volatile private var udpHost: String? = null

    // GameScrcpy transport: gs-server over its native UDP transport (GSCP/1).
    private var gscpSession: GscpUdpSession? = null

    suspend fun start(server: InputStream, surface: Surface, config: ScrcpyConfig = ScrcpyConfig()) {
        stop()
        val generation = ++sessionGeneration
        try {
            mutableState.value = ScrcpyState.InstallingServer
            adb.push(server, SERVER_PATH, 0x1A4)
            val scid = Random.nextInt(1, Int.MAX_VALUE)
            mutableState.value = ScrcpyState.StartingServer
            val command = buildServerCommand(config, scid)
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serverJob = scope!!.launch {
                var channel: AdbChannel? = null
                try {
                    // A long-lived shell() holds the facade's operation mutex, preventing
                    // diagnostics and device-management shell commands during mirroring.
                    // Own a raw public channel instead, and drain output without logging it.
                    channel = adb.open("shell:$command")
                    if (generation != sessionGeneration) return@launch
                    serverChannel = channel
                    drainServerOutput(channel)
                    if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                        mutableState.value = ScrcpyState.Failed(IllegalStateException("scrcpy server exited"))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(error)
                } finally {
                    channel?.close()
                    if (serverChannel === channel) serverChannel = null
                }
            }
            mutableState.value = ScrcpyState.ConnectingStreams
            val socketName = "scrcpy_${scid.toString(16).padStart(8, '0')}"
            videoChannel = openWithRetry("localabstract:$socketName")
            controlChannel = openWithRetry("localabstract:$socketName")
            controller = ControlMessageWriter(checkNotNull(controlChannel))
            if (config.turnScreenOff) {
                runCatching { checkNotNull(controller).setDisplayPower(false) }
                    .onFailure {
                        if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(it)
                    }
            }
            videoJob = scope!!.launch {
                runCatching {
                    VideoStreamDecoder(checkNotNull(videoChannel), surface) { videoSize ->
                        if (generation == sessionGeneration) {
                            mutableState.value = ScrcpyState.Streaming(videoSize)
                        }
                    }.run()
                }.onFailure {
                    if (generation == sessionGeneration && it !is kotlinx.coroutines.CancellationException) {
                        mutableState.value = ScrcpyState.Failed(it)
                    }
                }
            }
        } catch (error: Throwable) {
            if (generation == sessionGeneration) {
                stopChannels()
                if (error !is CancellationException) {
                    mutableState.value = ScrcpyState.Failed(error)
                }
            }
            throw error
        }
    }

    /**
     * Starts the network transport of `scrcpy-py-ddlx`. The server is still pushed and launched
     * over ADB, but video arrives over UDP and control messages use a direct TCP socket, which
     * avoids the double ADB tunnel and lowers latency.
     */
    suspend fun startUdp(
        server: InputStream,
        host: String,
        surface: Surface,
        config: ScrcpyConfig = ScrcpyConfig(),
    ) {
        stop()
        val generation = ++sessionGeneration
        udpHost = host
        try {
            mutableState.value = ScrcpyState.InstallingServer
            adb.push(server, UDP_SERVER_PATH, 0x1A4)
            // A previous stay-alive server would keep the ports bound; ask it to exit first.
            withContext(Dispatchers.IO) { terminateUdpServer(host) }
            delay(300)
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            // The server reverse-connects the file channel while accepting a client, so both
            // listeners must exist before the server is launched.
            val fileListener = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(UdpScrcpyProtocol.FILE_PORT))
            }
            fileServer = fileListener
            fileAcceptJob = scope!!.launch {
                while (isActive) {
                    val channel = try {
                        fileListener.accept()
                    } catch (error: Exception) {
                        break
                    }
                    fileChannels.add(channel)
                }
            }
            val udp = DatagramSocket(null as InetSocketAddress?).apply {
                reuseAddress = true
                receiveBufferSize = 4 * 1024 * 1024
                bind(InetSocketAddress(UdpScrcpyProtocol.VIDEO_PORT))
            }
            udpSocket = udp

            mutableState.value = ScrcpyState.StartingServer
            val command = buildUdpServerCommand(config)
            serverJob = scope!!.launch {
                var channel: AdbChannel? = null
                try {
                    channel = adb.open("shell:$command")
                    if (generation != sessionGeneration) return@launch
                    serverChannel = channel
                    drainServerOutput(channel)
                    if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                        mutableState.value = ScrcpyState.Failed(IllegalStateException("scrcpy server exited"))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(error)
                } finally {
                    channel?.close()
                    if (serverChannel === channel) serverChannel = null
                }
            }

            mutableState.value = ScrcpyState.ConnectingStreams
            wakeUdpServer(host)
            val control = openUdpControl(host)
            if (generation != sessionGeneration) return
            udpControlSocket = control
            Log.i(TAG, "UDP control connected to $host")

            val videoSize = receiveUdpHandshake(control, udp, config)
            if (generation != sessionGeneration) return
            Log.i(TAG, "UDP handshake complete, video=$videoSize")

            controller = ControlMessageWriter { message ->
                withContext(Dispatchers.IO) {
                    synchronized(controlWriteLock) {
                        control.getOutputStream().apply {
                            write(message)
                            flush()
                        }
                    }
                }
            }
            if (config.turnScreenOff) {
                runCatching { checkNotNull(controller).setDisplayPower(false) }
                    .onFailure {
                        if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(it)
                    }
            }

            videoJob = scope!!.launch {
                runCatching {
                    UdpVideoStreamDecoder(udp, surface, videoSize, { size ->
                        if (generation == sessionGeneration) mutableState.value = ScrcpyState.Streaming(size)
                    }, {
                        requestKeyframe()
                    }, { intervalMs, received, lost, bytes, queueDelayMs ->
                        controller?.sendReceiverReport(intervalMs, received, lost, bytes, queueDelayMs)
                    }).run()
                }.onFailure {
                    if (generation == sessionGeneration && it !is CancellationException) {
                        mutableState.value = ScrcpyState.Failed(it)
                    }
                }
            }
            if (generation == sessionGeneration) mutableState.value = ScrcpyState.Streaming(videoSize)
        } catch (error: Throwable) {
            if (generation == sessionGeneration) {
                Log.e(TAG, "UDP session failed", error)
                stopChannels()
                if (error !is CancellationException) {
                    mutableState.value = ScrcpyState.Failed(error)
                }
            }
            throw error
        }
    }

    /**
     * Starts the GameScrcpy server and mirrors through the GSCP/1 protocol over its native UDP
     * transport: video and control datagrams go straight to the phone, only the `app_process`
     * launch and the session token use the ADB shell.
     */
    suspend fun startGscp(
        server: InputStream,
        host: String,
        surface: Surface,
        config: ScrcpyConfig = ScrcpyConfig(),
    ) {
        stop()
        val generation = ++sessionGeneration
        try {
            mutableState.value = ScrcpyState.InstallingServer
            adb.push(server, GSCP_SERVER_PATH, 0x1A4)

            val random = SecureRandom()
            val token = ByteArray(16).also { random.nextBytes(it) }
            val suffix = ByteArray(8).also { random.nextBytes(it) }
                .joinToString("") { byte -> "%02x".format(byte) }
            val socketName = "gamescrcpy_$suffix"

            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ready = CompletableDeferred<Int>()
            serverJob = scope!!.launch {
                var channel: AdbChannel? = null
                try {
                    channel = adb.open("shell:${buildGscpServerCommand(socketName)}")
                    if (generation != sessionGeneration) return@launch
                    serverChannel = channel
                    channel.write(GscpProtocol.tokenLine(token))
                    awaitGscpReady(channel, ready)
                    drainServerOutput(channel)
                    if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                        mutableState.value = ScrcpyState.Failed(IllegalStateException("gs-server exited"))
                    }
                } catch (error: CancellationException) {
                    ready.completeExceptionally(error)
                    throw error
                } catch (error: Throwable) {
                    ready.completeExceptionally(error)
                    if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(error)
                } finally {
                    channel?.close()
                    if (serverChannel === channel) serverChannel = null
                }
            }
            val udpPort = try {
                withTimeout(GSCP_READY_TIMEOUT_MILLIS) { ready.await() }
            } catch (timeout: TimeoutCancellationException) {
                throw IOException("gs-server did not become ready in time", timeout)
            }
            if (generation != sessionGeneration) return

            mutableState.value = ScrcpyState.ConnectingStreams
            val session = GscpUdpSession(
                token = token,
                host = host,
                port = udpPort,
                config = config,
                surface = surface,
                scope = checkNotNull(scope),
                onVideoSize = { videoSize ->
                    if (generation == sessionGeneration) {
                        mutableState.value = ScrcpyState.Streaming(videoSize)
                    }
                },
                onFailure = { error ->
                    if (generation == sessionGeneration) {
                        mutableState.value = ScrcpyState.Failed(error)
                    }
                },
            )
            gscpSession = session
            session.start()
            if (config.turnScreenOff) {
                runCatching { session.setDisplayPower(false) }
                    .onFailure {
                        if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(it)
                    }
            }
        } catch (error: Throwable) {
            if (generation == sessionGeneration) {
                Log.e(TAG, "GSCP session failed", error)
                stopChannels()
                // A handshake timeout is a CancellationException, but it is still a real failure;
                // stop() bumps the generation first, so an intentional stop never reaches here.
                mutableState.value = ScrcpyState.Failed(error)
            }
            throw error
        }
    }

    private suspend fun openUdpControl(host: String): Socket = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        repeat(75) { attempt ->
            try {
                return@withContext Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, UdpScrcpyProtocol.CONTROL_PORT), 800)
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                // The server needs a moment to load its dex and bind the discovery port; wake it
                // again periodically so a packet sent during startup is not lost.
                if (attempt % 8 == 7) sendWakeUdp(host)
                delay(200)
            }
        }
        throw IllegalStateException(
            "Timed out connecting to $host:${UdpScrcpyProtocol.CONTROL_PORT}",
            lastError,
        )
    }

    suspend fun injectTouch(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float) {
        val videoSize = (state.value as? ScrcpyState.Streaming)?.videoSize ?: return
        gscpSession?.let {
            it.injectTouch(action, pointerId, x, y, pressure, videoSize)
            return
        }
        controller?.injectTouch(action, pointerId, x, y, videoSize, pressure)
    }

    suspend fun injectKey(action: Int, keyCode: Int) {
        gscpSession?.let {
            it.injectKey(action, keyCode)
            return
        }
        controller?.injectKey(action, keyCode)
    }

    /**
     * Applies display power to a running session, so the screen-off option can also be toggled
     * mid-stream. Stopping the session intentionally leaves the target display in its current
     * state: screen-off mirroring is meant to continue using the device while its screen is off.
     */
    suspend fun setDisplayPower(on: Boolean) {
        gscpSession?.let {
            it.setDisplayPower(on)
            return
        }
        controller?.setDisplayPower(on)
    }

    /**
     * Asks the running server for an immediate key frame. The UDP video transport calls this when
     * it detects missing datagrams, so a lossy link recovers in one frame instead of waiting for
     * the periodic key frame.
     */
    suspend fun requestKeyframe() {
        controller?.requestKeyframe()
    }

    fun stop() {
        sessionGeneration++
        stopChannels()
        mutableState.value = ScrcpyState.Idle
    }

    private fun stopChannels() {
        udpHost?.let { host ->
            udpHost = null
            terminateUdpServer(host)
        }
        videoJob?.cancel()
        videoJob = null
        serverJob?.cancel()
        serverJob = null
        serverChannel?.close()
        serverChannel = null
        fileAcceptJob?.cancel()
        fileAcceptJob = null
        fileServer?.close()
        fileServer = null
        synchronized(fileChannels) {
            fileChannels.forEach { runCatching { it.close() } }
            fileChannels.clear()
        }
        gscpSession?.close()
        gscpSession = null
        udpControlSocket?.close()
        udpControlSocket = null
        udpSocket?.close()
        udpSocket = null
        scope?.cancel()
        scope = null
        videoChannel?.close()
        videoChannel = null
        controlChannel?.close()
        controlChannel = null
        controller = null
    }

    private suspend fun openWithRetry(service: String): AdbChannel {
        var lastError: Throwable? = null
        repeat(40) {
            try {
                return adb.open(service)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                delay(100)
            }
        }
        throw IllegalStateException("Timed out opening $service", lastError)
    }

    override fun close() = stop()

    private companion object {
        const val TAG = "ScrcpyUdp"
    }

    private val controlWriteLock = Any()
}

/** Version of the bundled `scrcpy-server` asset; must always match it. */
internal const val SERVER_VERSION = "5.0.1"
internal const val SERVER_PATH = "/data/local/tmp/ascrcpy-server.jar"

/** Shell command that starts the bundled scrcpy server with the options the client parses. */
internal fun buildServerCommand(config: ScrcpyConfig, scid: Int): String = buildString {
    append("CLASSPATH=$SERVER_PATH app_process / com.genymobile.scrcpy.Server $SERVER_VERSION ")
    append("scid=${scid.toString(16).padStart(8, '0')} tunnel_forward=true ")
    append("audio=false video_codec=h264 max_size=${config.maxSize} ")
    append("video_bit_rate=${config.videoBitRate} max_fps=${config.maxFps} ")
    append("send_device_meta=false send_dummy_byte=false cleanup=false")
}

/** Version baked into the `scrcpy-py-ddlx` server; the server rejects any other client version. */
internal const val UDP_SERVER_VERSION = "3.3.4"
internal const val UDP_SERVER_PATH = "/data/local/tmp/ascrcpy-udp-server.apk"

/** Version of the bundled GameScrcpy `gs-server`; must match the GSCP/1 protocol it speaks. */
internal const val GSCP_SERVER_VERSION = "2.3.0"
internal const val GSCP_SERVER_PATH = "/data/local/tmp/ascrcpy-gs-server.apk"
internal const val GSCP_READY_TIMEOUT_MILLIS = 30_000L

/** Shell command that starts `gs-server`; the session token is written to its stdin separately. */
internal fun buildGscpServerCommand(socketName: String): String = buildString {
    append("trap '' HUP PIPE; CLASSPATH=$GSCP_SERVER_PATH ")
    append("exec app_process / com.gamescrcpy.server.Main ")
    append("${GscpProtocol.PROTOCOL_VERSION} socket=$socketName transport=udp udpPort=0 ")
    append("lingerMs=15000 log=info")
}

/** Waits for `GS_READY <version> udp=<port>` and returns the port the server bound. */
private suspend fun awaitGscpReady(channel: AdbChannel, ready: CompletableDeferred<Int>): Int {
    val buffer = ByteArray(512)
    val text = StringBuilder()
    while (true) {
        val count = channel.read(buffer, 0, buffer.size)
        if (count < 0) throw IOException("gs-server exited before it was ready")
        if (count == 0) continue
        text.append(String(buffer, 0, count, Charsets.UTF_8))
        val failure = Regex("GS_FAILED ([^\\r\\n]*)").find(text)
        if (failure != null) throw IOException("gs-server failed: ${failure.groupValues[1]}")
        val match = Regex("GS_READY\\s+\\d+(?:\\s+udp=(\\d+))?").find(text)
        if (match != null) {
            val port = match.groupValues[1].toIntOrNull()
                ?: throw IOException("gs-server did not report a UDP port: ${match.value}")
            if (!ready.isCompleted) ready.complete(port)
            return port
        }
        if (text.length > 8192) text.delete(0, text.length - 1024)
    }
}

/** Shell command that starts the network-mode server: TCP control + UDP video. */
internal fun buildUdpServerCommand(config: ScrcpyConfig): String = buildString {
    append("CLASSPATH=$UDP_SERVER_PATH app_process / com.genymobile.scrcpy.Server $UDP_SERVER_VERSION ")
    append("control_port=${UdpScrcpyProtocol.CONTROL_PORT} ")
    append("video_port=${UdpScrcpyProtocol.VIDEO_PORT} ")
    append("audio_port=27186 ")
    append("file_port=${UdpScrcpyProtocol.FILE_PORT} ")
    append("discovery_port=${UdpScrcpyProtocol.DISCOVERY_PORT} ")
    append("video=true audio=false control=true ")
    append("video_codec=h264 max_size=${config.maxSize} ")
    append("video_bit_rate=${config.videoBitRate} max_fps=${config.maxFps} ")
    append("send_device_meta=true send_dummy_byte=true ")
    append("stay_alive=true max_connections=10 cleanup=false")
}
