package com.android.systemui.carplay.connect

import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Short-lived local HTTP server serving a single diagnostic report over LAN/hotspot with a
 * one-time token. Stops after a successful download, dialog dismissal, or 3 minutes (ported from CarDeck).
 */
class DiagnosticDownloadServer private constructor(
    private val socket: ServerSocket,
    private val body: ByteArray,
    private val fileName: String,
    private val token: String,
    val url: String,
    private val onDownloaded: () -> Unit,
) {
    @Volatile private var closed = false
    private val downloadCompleted = AtomicBoolean(false)
    private val invalidTokenProbes = AtomicInteger(0)
    private val activeClients = AtomicInteger(0)
    private val clientExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_CLIENTS) { task ->
        Thread(task, "cardeck-report-http-client").apply { isDaemon = true }
    }

    val port: Int get() = socket.localPort

    init {
        Thread({
            while (!closed) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                if (closed || activeClients.incrementAndGet() > MAX_CONCURRENT_CLIENTS) {
                    activeClients.decrementAndGet()
                    runCatching { client.close() }
                    continue
                }
                try {
                    clientExecutor.execute {
                        try {
                            handleClient(client)
                        } finally {
                            activeClients.decrementAndGet()
                            runCatching { client.close() }
                        }
                    }
                } catch (_: Exception) {
                    activeClients.decrementAndGet()
                    runCatching { client.close() }
                }
            }
        }, "cardeck-report-http").apply { isDaemon = true; start() }
        Thread({
            val deadline = System.nanoTime() + LIFETIME_NANOS
            while (!closed && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
            close()
        }, "cardeck-report-http-limit").apply { isDaemon = true; start() }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = CLIENT_TIMEOUT_MILLIS
            val deadlineNanos = System.nanoTime() + CLIENT_HEAD_DEADLINE_NANOS
            val request = readHead(client.getInputStream(), deadlineNanos)
            val reply = diagnosticHttpReply(request, body, fileName, token)
            val out = client.getOutputStream()
            out.write(reply.header)
            if (reply.body != null) out.write(reply.body)
            out.flush()
            if (reply.completedDownload && downloadCompleted.compareAndSet(false, true)) {
                runCatching { onDownloaded() }
                close()
            } else if (reply.invalidToken && invalidTokenProbes.incrementAndGet() >= MAX_INVALID_TOKEN_PROBES) {
                close()
            }
        } catch (_: IOException) {
        }
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
        runCatching { clientExecutor.shutdownNow() }
    }

    companion object {
        private const val LIFETIME_NANOS = 180_000_000_000L
        private const val PREFERRED_PORT = 18765
        private const val TOKEN_BYTES = 16
        private const val CLIENT_TIMEOUT_MILLIS = 4_000
        private const val CLIENT_HEAD_DEADLINE_NANOS = 4_000_000_000L
        private const val MAX_CONCURRENT_CLIENTS = 4
        internal const val MAX_INVALID_TOKEN_PROBES = 20

        @JvmStatic
        @JvmOverloads
        fun start(
            body: ByteArray,
            fileName: String,
            advertise: String? = null,
            onDownloaded: () -> Unit = {},
        ): DiagnosticDownloadServer? {
            val host = advertise ?: selectLanIpv4(localIpv4())?.hostAddress ?: return null
            val token = token()
            val socket = bind(host)
            val port = socket.localPort
            return DiagnosticDownloadServer(socket, body, fileName, token, "http://$host:$port/d/$token", onDownloaded)
        }

        private fun bind(host: String): ServerSocket {
            val bindAddress = InetAddress.getByName(host)
            val preferred = ServerSocket()
            try {
                preferred.bind(InetSocketAddress(bindAddress, PREFERRED_PORT))
                return preferred
            } catch (_: IOException) {
                runCatching { preferred.close() }
            }
            return ServerSocket(0, 50, bindAddress)
        }

        private fun token(): String {
            val bytes = ByteArray(TOKEN_BYTES)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}

class DiagnosticHttpReply(
    val header: ByteArray,
    val body: ByteArray?,
    val completedDownload: Boolean = false,
    val invalidToken: Boolean = false,
)

fun diagnosticHttpReply(request: String, body: ByteArray, fileName: String, token: String): DiagnosticHttpReply {
    val line = request.lineSequence().firstOrNull()?.trim().orEmpty()
    val parts = line.split(' ')
    if (parts.size < 2) return httpStatus(400, "Bad Request")
    val method = parts[0]
    if (method != "GET" && method != "HEAD") return httpStatus(405, "Method Not Allowed")
    val path = parts[1].substringBefore('?')
    val expected = "/d/$token".toByteArray(Charsets.UTF_8)
    val actual = path.toByteArray(Charsets.UTF_8)
    if (!MessageDigest.isEqual(expected, actual)) return httpStatus(404, "Not Found", invalidToken = true)
    val safeName = fileName.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }.ifEmpty { "report.txt" }
    val header = buildString {
        append("HTTP/1.1 200 OK\r\n")
        append("Content-Type: application/octet-stream\r\n")
        append("Content-Disposition: attachment; filename=\"")
        append(safeName)
        append("\"\r\n")
        append("Content-Length: ")
        append(body.size)
        append("\r\n")
        append("Connection: close\r\n")
        append("Cache-Control: no-store\r\n")
        append("\r\n")
    }.toByteArray(Charsets.US_ASCII)
    return DiagnosticHttpReply(header, if (method == "HEAD") null else body, completedDownload = method == "GET")
}

fun selectLanIpv4(addresses: List<InetAddress>): Inet4Address? =
    addresses.filterIsInstance<Inet4Address>().filter { address ->
        !address.isLoopbackAddress && !address.isLinkLocalAddress &&
            !address.isMulticastAddress && !address.isAnyLocalAddress
    }.minByOrNull { rankLanIpv4(it) }

fun localIpv4(): List<InetAddress> = runCatching {
    Collections.list(NetworkInterface.getNetworkInterfaces()).flatMap { nic ->
        if (!nic.isUp || nic.isLoopback) emptyList() else Collections.list(nic.inetAddresses)
    }
}.getOrDefault(emptyList())

private fun rankLanIpv4(address: Inet4Address): Int {
    val part = address.address
    val a = part[0].toInt() and 0xFF
    val b = part[1].toInt() and 0xFF
    val c = part[2].toInt() and 0xFF
    val d = part[3].toInt() and 0xFF
    return when {
        a == 192 && b == 168 && c == 43 && d == 1 -> 0
        a == 192 && b == 168 && d == 1 -> 1
        a == 192 && b == 168 -> 2
        a == 10 -> 3
        a == 172 && b in 16..31 -> 4
        else -> 5
    }
}

private fun httpStatus(code: Int, reason: String, invalidToken: Boolean = false): DiagnosticHttpReply {
    val text = reason.toByteArray(Charsets.US_ASCII)
    val header = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain\r\nContent-Length: ${text.size}\r\nConnection: close\r\n\r\n"
        .toByteArray(Charsets.US_ASCII)
    return DiagnosticHttpReply(header, text, invalidToken = invalidToken)
}

private const val MAX_HEAD_BYTES = 8192

internal fun readHead(input: InputStream, deadlineNanos: Long = Long.MAX_VALUE): String {
    val buf = ByteArray(MAX_HEAD_BYTES)
    var len = 0
    var matched = 0
    while (len < buf.size) {
        if (deadlineNanos != Long.MAX_VALUE && System.nanoTime() > deadlineNanos) {
            throw IOException("HTTP header read timed out")
        }
        val value = input.read()
        if (value < 0) break
        val b = value.toByte()
        buf[len++] = b
        matched = when {
            matched == 0 && b == '\r'.code.toByte() -> 1
            matched == 1 && b == '\n'.code.toByte() -> 2
            matched == 2 && b == '\r'.code.toByte() -> 3
            matched == 3 && b == '\n'.code.toByte() -> 4
            b == '\r'.code.toByte() -> 1
            else -> 0
        }
        if (matched == 4) break
    }
    return String(buf, 0, len, Charsets.ISO_8859_1)
}
