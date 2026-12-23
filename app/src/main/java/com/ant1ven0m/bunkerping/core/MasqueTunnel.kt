package com.ant1ven0m.bunkerping.core

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Запускает MASQUE-ядро libmasque.so (собрано из usque, MIT) дочерним процессом
 * и обслуживает его запросы через Unix-сокет в приватной папке приложения:
 * VPN-интерфейс (TUN fd) и исключение каждого сокета ядра из VPN (VpnService.protect),
 * иначе туннель ушёл бы сам в себя. События ядро пишет в stdout, по одному JSON в строке.
 */
class MasqueTunnel(
    private val context: Context,
    private val protect: (Int) -> Boolean,
    private val onConnected: () -> Unit = {},
    private val onDisconnected: (String) -> Unit = {},
    private val onStats: (Long, Long) -> Unit = { _, _ -> },
    private val onFatal: (String) -> Unit = {},
) {
    private val binary = File(context.applicationInfo.nativeLibraryDir, BINARY)
    private val socketFile = File(context.noBackupFilesDir, "masque.sock")

    private var process: Process? = null
    private var server: LocalServerSocket? = null
    private var tun: ParcelFileDescriptor? = null

    @Volatile
    private var stopping = false

    /** Собрано не для каждой ABI: на x86-эмуляторах без бинарника. */
    val available: Boolean get() = binary.exists()

    /** [endpoint] — host:port; по умолчанию адрес из регистрации. */
    @Synchronized
    fun start(
        tun: ParcelFileDescriptor,
        account: MasqueAccount,
        route: MasqueRoute,
        sni: String,
        mtu: Int,
        endpoint: String = "${account.endpointV4}:$PORT",
    ) {
        stop()
        stopping = false
        this.tun = tun

        socketFile.delete()
        val listening = LocalSocket(LocalSocket.SOCKET_STREAM)
        listening.bind(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val startedServer = LocalServerSocket(listening.fileDescriptor).also { server = it }

        val startedProcess = ProcessBuilder(binary.absolutePath, socketFile.absolutePath).start()
            .also { process = it }
        startedProcess.send(coreConfig(account, route, sni, mtu, endpoint))

        thread(name = "masque-control", isDaemon = true) { serve(startedServer, tun.fileDescriptor) }
        thread(name = "masque-events", isDaemon = true) { readEvents(startedProcess) }
        thread(name = "masque-log", isDaemon = true) {
            runCatching {
                startedProcess.errorStream.bufferedReader().forEachLine {
                    // Шум link-local IPv6 (hop limit 1) не проходит через туннель — не засоряем лог.
                    if (HOP_LIMIT_NOISE !in it) Log.d(TAG, it)
                }
            }
        }
    }

    private fun Process.send(message: JSONObject) {
        outputStream.write((message.toString() + "\n").toByteArray())
        outputStream.flush()
    }

    @Synchronized
    fun stop() {
        stopping = true
        process?.destroy()
        runCatching { process?.outputStream?.close() }
        process?.waitForExitQuietly()
        process = null
        runCatching { server?.close() }
        server = null
        runCatching { tun?.close() }
        tun = null
        socketFile.delete()
    }

    private fun coreConfig(
        account: MasqueAccount,
        route: MasqueRoute,
        sni: String,
        mtu: Int,
        endpoint: String,
    ) = JSONObject()
        .put("private_key", account.privateKey)
        .put("endpoint_pub_key", account.endpointPublicKey)
        .put("endpoint", endpoint)
        .put("http2", route.http2)
        .put("sni", if (route.disguisedSni) sni else OFFICIAL_SNI)
        .put("mtu", mtu)

    private fun serve(server: LocalServerSocket, tunFd: FileDescriptor) {
        try {
            server.accept().use { socket ->
                val input = socket.inputStream
                val output = socket.outputStream
                while (true) {
                    when (input.read()) {
                        -1 -> return
                        REQUEST_TUN -> {
                            socket.setFileDescriptorsForSend(arrayOf(tunFd))
                            output.write(1)
                            socket.setFileDescriptorsForSend(null)
                        }
                        REQUEST_PROTECT -> {
                            val received = socket.ancillaryFileDescriptors?.firstOrNull()
                            val ok = received != null && runCatching {
                                ParcelFileDescriptor.dup(received).use { pfd -> protect(pfd.fd) }
                            }.getOrDefault(false)
                            received?.let { runCatching { Os.close(it) } }
                            output.write(if (ok) 1 else 0)
                        }
                        else -> return
                    }
                }
            }
        } catch (e: IOException) {
            // Сокет закрыт stop() или процесс ядра завершился.
            Log.d(TAG, "control connection ended: ${e.message}")
        }
    }

    private fun readEvents(process: Process) {
        var failure: String? = null
        var fatalReported = false
        runCatching {
            process.inputStream.bufferedReader().forEachLine { line ->
                if (this.process !== process) return@forEachLine
                val event = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                when (event.optString("event")) {
                    "connected" -> onConnected()
                    "disconnected" -> {
                        failure = event.optString("error")
                        onDisconnected(failure?.takeIf { it.isNotBlank() } ?: "соединение потеряно")
                    }
                    "stats" -> onStats(event.optLong("rx"), event.optLong("tx"))
                    "fatal" -> {
                        failure = event.optString("error")
                        fatalReported = true
                        onFatal(failure?.takeIf { it.isNotBlank() } ?: "ошибка MASQUE")
                    }
                }
            }
        }
        if (this.process === process && !stopping && !fatalReported) {
            onFatal(failure?.takeIf { it.isNotBlank() } ?: "процесс MASQUE завершился")
        }
    }

    private fun Process.waitForExitQuietly() {
        runCatching {
            val deadline = System.currentTimeMillis() + STOP_WAIT_MS
            while (isAlive && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
            if (isAlive) destroyForcibly()
        }
    }

    private companion object {
        const val TAG = "BunkerPing/Masque"
        /** Упакован как .so, чтобы Android извлёк его исполняемым рядом с libam-go.so. */
        const val BINARY = "libmasque.so"
        const val PORT = 443
        const val OFFICIAL_SNI = "consumer-masque.cloudflareclient.com"
        const val HOP_LIMIT_NOISE = "Hop Limit too small"
        const val REQUEST_TUN = 'T'.code
        const val REQUEST_PROTECT = 'P'.code
        const val POLL_MS = 100L
        const val STOP_WAIT_MS = 1_000L
    }
}
