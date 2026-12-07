package com.mysocial.mesh.utils

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency Kotlin ServerSocket HTTP server.
 * Serves the installed base APK (context.applicationInfo.sourceDir) over local Wi-Fi / Hotspot
 * to allow friends to download the app with zero internet.
 */
class OfflineApkServer(private val context: Context) {
    private val tag = "OfflineApkServer"
    private var serverSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)

    var localIp: String = "127.0.0.1"
        private set

    var port: Int = 8080
        private set

    val apkDownloadUrl: String
        get() = "http://$localIp:$port/mysocial.apk"

    suspend fun start(preferredPort: Int = 8080): Boolean = withContext(Dispatchers.IO) {
        if (isRunning.get()) return@withContext true

        localIp = findLocalIpAddress() ?: "127.0.0.1"
        val apkFile = File(context.applicationInfo.sourceDir)
        if (!apkFile.exists() || !apkFile.canRead()) {
            Log.e(tag, "Source APK cannot be read at ${apkFile.absolutePath}")
            return@withContext false
        }

        try {
            // Try preferredPort, if busy fallback to ephemeral port 0
            val socket = try {
                ServerSocket(preferredPort)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = socket
            port = socket.localPort
            isRunning.set(true)

            Thread({
                listenLoop(socket, apkFile)
            }, "OfflineApkServerThread").start()

            Log.i(tag, "Offline APK Server started at $apkDownloadUrl (APK size: ${apkFile.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.e(tag, "Failed to start OfflineApkServer: ${e.message}", e)
            false
        }
    }

    private fun listenLoop(server: ServerSocket, apkFile: File) {
        while (isRunning.get() && !server.isClosed) {
            try {
                val client = server.accept()
                client.soTimeout = SOCKET_TIMEOUT_MS
                val current = activeClients.incrementAndGet()
                if (current > MAX_CONCURRENT_CLIENTS) {
                    activeClients.decrementAndGet()
                    try {
                        client.use { s ->
                            val out = s.getOutputStream()
                            val err503 = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 5\r\nConnection: close\r\n\r\n"
                            out.write(err503.toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    } catch (_: Exception) {}
                    continue
                }
                Thread({
                    try {
                        handleClient(client, apkFile)
                    } finally {
                        activeClients.decrementAndGet()
                    }
                }, "ApkClientHandler").start()
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun handleClient(socket: Socket, apkFile: File) {
        try {
            socket.use { s ->
                val reader = s.getInputStream().bufferedReader()
                val requestLine = reader.readLine() ?: return
                // Drain remaining request headers
                while (true) {
                    val header = reader.readLine()
                    if (header.isNullOrBlank()) break
                }

                val out = BufferedOutputStream(s.getOutputStream())
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: "GET"
                val path = parts.getOrNull(1) ?: "/"

                if (path == "/mysocial.apk" || path == "/" || path.startsWith("/mysocial.apk?")) {
                    val fileLength = apkFile.length()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/vnd.android.package-archive\r\n")
                        append("Content-Length: $fileLength\r\n")
                        append("Content-Disposition: attachment; filename=\"mysocial.apk\"\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(header.toByteArray(Charsets.UTF_8))
                    if (!method.equals("HEAD", ignoreCase = true)) {
                        FileInputStream(apkFile).use { fis ->
                            val buffer = ByteArray(65536)
                            var read: Int
                            while (fis.read(buffer).also { read = it } != -1) {
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                    out.flush()
                } else {
                    val notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(notFound.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        } catch (e: Exception) {
            Log.d(tag, "Client connection finished: ${e.message}")
        }
    }

    fun stop() {
        if (isRunning.compareAndSet(true, false)) {
            try {
                serverSocket?.close()
            } catch (_: Exception) {}
            serverSocket = null
            Log.i(tag, "Offline APK Server stopped")
        }
    }

    private val activeClients = java.util.concurrent.atomic.AtomicInteger(0)

    companion object {
        const val MAX_CONCURRENT_CLIENTS = 4
        const val SOCKET_TIMEOUT_MS = 15_000

        private val IGNORED_INTERFACE_PREFIXES = listOf(
            "rmnet", "ccmni", "pdp", "tun", "ppp", "clat", "v4-rmnet", "dummy", "lo"
        )
        private val PREFERRED_WIFI_PREFIXES = listOf(
            "ap", "swlan", "wlan", "wifi", "p2p"
        )
        private val SECONDARY_LAN_PREFIXES = listOf(
            "eth", "en", "rndis", "usb"
        )

        internal fun isPrivateLanIpv4(host: String): Boolean {
            val parts = host.split(".")
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return when {
                a == 10 -> true
                a == 192 && b == 168 -> true
                a == 172 && b in 16..31 -> true
                else -> false
            }
        }

        internal fun selectBestLocalIpv4(candidates: List<Pair<String, String>>): String? {
            val filtered = candidates.filter { (ifaceRaw, host) ->
                val iface = ifaceRaw.lowercase()
                host.isNotBlank() &&
                    !host.startsWith("127.") &&
                    !host.startsWith("169.254.") &&
                    host != "0.0.0.0" &&
                    IGNORED_INTERFACE_PREFIXES.none { iface.startsWith(it) }
            }
            if (filtered.isEmpty()) return null

            // Priority 1: SoftAP Hotspot or Wi-Fi LAN interface
            filtered.firstOrNull { (iface, host) ->
                val lower = iface.lowercase()
                PREFERRED_WIFI_PREFIXES.any { lower.startsWith(it) } && isPrivateLanIpv4(host)
            }?.let { return it.second }

            filtered.firstOrNull { (iface, _) ->
                val lower = iface.lowercase()
                PREFERRED_WIFI_PREFIXES.any { lower.startsWith(it) }
            }?.let { return it.second }

            // Priority 2: Ethernet / USB tethering LAN interface
            filtered.firstOrNull { (iface, _) ->
                val lower = iface.lowercase()
                SECONDARY_LAN_PREFIXES.any { lower.startsWith(it) }
            }?.let { return it.second }

            // Priority 3: Any other private LAN IPv4 (never cellular/VPN since filtered out above)
            return filtered.firstOrNull { (_, host) -> isPrivateLanIpv4(host) }?.second
                ?: filtered.firstOrNull()?.second
        }

        fun findLocalIpAddress(): String? {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                val candidates = mutableListOf<Pair<String, String>>()
                for (iface in interfaces) {
                    if (iface.isLoopback || !iface.isUp) continue
                    val name = iface.name ?: ""
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val host = addr.hostAddress ?: continue
                            candidates.add(name to host)
                        }
                    }
                }
                selectBestLocalIpv4(candidates)
            } catch (_: Exception) {
                null
            }
        }
    }
}

