package com.sifirepeater

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ProxyServer(
    val bindAddress: Inet4Address,
    private val onError: (Exception) -> Unit,
    private val apkSource: (() -> ByteArray?)? = null,
) : Closeable {
    private val workers: ExecutorService = Executors.newCachedThreadPool()
    private val listeners = mutableListOf<ServerSocket>()
    private val proxyStats = ProxyStats()
    @Volatile
    private var closed = false

    @Synchronized
    fun start() {
        check(listeners.isEmpty()) { "Proxy server has already been started" }
        try {
            listeners += createListener(HTTP_PORT).also { server ->
                workers.execute { acceptLoop(server, ::handleHttpClient) }
            }
            listeners += createListener(SOCKS_PORT).also { server ->
                workers.execute { acceptLoop(server, ::handleSocksClient) }
            }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    override fun close() {
        closed = true
        listeners.forEach { runCatching { it.close() } }
        listeners.clear()
        workers.shutdownNow()
    }

    fun statsSnapshot(): ProxyStatsSnapshot = proxyStats.snapshot()

    fun resetStats() = proxyStats.resetTotals()

    private fun createListener(port: Int): ServerSocket =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, port), 16)
        }

    private fun acceptLoop(server: ServerSocket, handler: (Socket) -> Unit) {
        while (!closed && !server.isClosed) {
            try {
                val client = server.accept()
                proxyStats.connectionOpened()
                try {
                    workers.execute {
                        client.use { socket ->
                            socket.soTimeout = CLIENT_TIMEOUT_MS
                            try {
                                handler(socket)
                            } catch (_: Exception) {
                                // Client disconnects and malformed proxy requests are isolated.
                            } finally {
                                proxyStats.connectionClosed()
                            }
                        }
                    }
                } catch (error: Exception) {
                    proxyStats.connectionClosed()
                    client.close()
                    throw error
                }
            } catch (_: SocketException) {
                if (!closed) onError(SocketException("Proxy listener stopped unexpectedly"))
                return
            } catch (error: Exception) {
                if (!closed) onError(error)
                return
            }
        }
    }

    private fun handleHttpClient(client: Socket) {
        val input = client.getInputStream()
        val headerBytes = readHttpHeaders(input) ?: return
        val headerText = headerBytes.toString(Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty().split(' ', limit = 3)
        if (requestLine.size != 3) {
            writeHttpError(client.getOutputStream(), 400, "Bad Request")
            return
        }

        val localUri = runCatching { URI(requestLine[1]) }.getOrNull()
        val localHostHeader = lines.drop(1)
            .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
        val localHost = localUri?.host ?: localHostHeader?.substringBefore(':')
        val targetPath = localUri?.path ?: requestLine[1].substringBefore('?')
        val isLocalHost = localHost == bindAddress.hostAddress ||
            localHost.equals("localhost", ignoreCase = true) ||
            localHost == "127.0.0.1"
        if (requestLine[0].equals("GET", ignoreCase = true) &&
            isLocalHost &&
            (targetPath == "/" || targetPath == "/sifi-receiver.apk")
        ) {
            handleLocalHttp(client, targetPath)
            return
        }

        if (requestLine[0].equals("CONNECT", ignoreCase = true)) {
            val (host, port) = parseAuthority(requestLine[1], DEFAULT_HTTPS_PORT)
            val upstream = connect(host, port)
            upstream.use { remote ->
                client.getOutputStream().write(
                    "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
                )
                relay(client, remote)
            }
            return
        }

        val uri = runCatching { URI(requestLine[1]) }.getOrNull()
        val hostHeader = lines.drop(1)
            .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
        val hostAuthority = hostHeader?.let { parseAuthority(it, DEFAULT_HTTP_PORT) }
        val host = uri?.host ?: hostAuthority?.first
        if (host.isNullOrBlank()) {
            writeHttpError(client.getOutputStream(), 400, "Missing Host")
            return
        }
        val port = uri?.port?.takeIf { it > 0 } ?: hostAuthority?.second ?: DEFAULT_HTTP_PORT
        if (lines.drop(1).any { it.startsWith("Transfer-Encoding:", ignoreCase = true) }) {
            writeHttpError(client.getOutputStream(), 501, "Chunked Requests Not Supported")
            return
        }
        val path = if (uri != null && uri.isAbsolute) {
            (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
        } else {
            requestLine[1]
        }
        val upstream = connect(host, port)
        upstream.use { remote ->
            val output = counted(remote.getOutputStream(), proxyStats::recordFromClient)
            output.write("${requestLine[0]} $path ${requestLine[2]}\r\n".toByteArray(Charsets.ISO_8859_1))
            val forwardedHeaders = lines.drop(1)
                .filter { it.isNotBlank() }
                .filterNot {
                    it.startsWith("Proxy-Connection:", ignoreCase = true) ||
                        it.startsWith("Proxy-Authorization:", ignoreCase = true) ||
                        it.startsWith("Connection:", ignoreCase = true)
                }
            forwardedHeaders.forEach {
                output.write("$it\r\n".toByteArray(Charsets.ISO_8859_1))
            }
            output.write("Connection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            val contentLength = lines.drop(1)
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toLongOrNull()
                ?: 0L
            copyExactly(input, output, contentLength)
            output.flush()
            remote.soTimeout = CLIENT_TIMEOUT_MS
            remote.getInputStream().copyTo(counted(client.getOutputStream(), proxyStats::recordToClient))
        }
    }

    private fun handleLocalHttp(client: Socket, path: String) {
        val output = client.getOutputStream()
        if (path == "/sifi-receiver.apk") {
            val bytes = apkSource?.invoke()
            if (bytes == null) {
                writeHttpError(output, 404, "Receiver APK Not Found")
                return
            }
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/vnd.android.package-archive\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Content-Disposition: attachment; filename=\"sifi-receiver-debug.apk\"\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.ISO_8859_1))
            output.write(bytes)
            output.flush()
            return
        }

        val html = """
            <!doctype html>
            <html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Sifi</title></head>
            <body style="font-family:sans-serif;max-width:42rem;margin:2rem auto;padding:0 1rem">
            <h1>Sifi Repeater</h1>
            <p>Download the TV app, then install it from the TV's Downloads or file manager.</p>
            <p><a href="/sifi-receiver.apk" style="font-size:1.3rem">Download sifi-receiver-debug.apk</a></p>
            <p>The Sifi phone app shows the Wi-Fi Direct network name and password. Once the
            TV is connected, set the HTTP proxy to <code>http://${bindAddress.hostAddress}:8080</code>
            or the SOCKS5 proxy to <code>${bindAddress.hostAddress}:1080</code>.</p>
            <p>A TV without the Sifi Receiver app can still use those proxies.</p>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${html.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(html)
        output.flush()
    }

    private fun handleSocksClient(client: Socket) {
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val versionAndCount = input.readExact(2) ?: return
        if (versionAndCount[0] != SOCKS_VERSION) return
        val methods = input.readExact(versionAndCount[1].toInt() and 0xff) ?: return
        if (methods.none { it == NO_AUTH_METHOD }) {
            output.write(byteArrayOf(SOCKS_VERSION, 0xff.toByte()))
            return
        }
        output.write(byteArrayOf(SOCKS_VERSION, NO_AUTH_METHOD))

        val request = input.readExact(4) ?: return
        if (request[0] != SOCKS_VERSION || request[1] != CONNECT_COMMAND || request[2] != 0.toByte()) {
            writeSocksFailure(output, COMMAND_UNSUPPORTED)
            return
        }
        val host = when (request[3].toInt() and 0xff) {
            IPV4_TYPE -> input.readExact(4)?.joinToString(".") { it.toUByte().toString() }
            DOMAIN_TYPE -> {
                val size = input.readExact(1)?.get(0)?.toInt()?.and(0xff) ?: return
                input.readExact(size)?.toString(Charsets.ISO_8859_1)
            }
            IPV6_TYPE -> input.readExact(16)?.let { bytes ->
                (0 until 8).joinToString(":") { index ->
                    "%02x%02x".format(bytes[index * 2], bytes[index * 2 + 1])
                }
            }
            else -> null
        }
        val portBytes = input.readExact(2)
        if (host.isNullOrBlank() || portBytes == null) {
            writeSocksFailure(output, ADDRESS_UNSUPPORTED)
            return
        }
        val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
        try {
            connect(host, port).use { upstream ->
                output.write(socksReply(SUCCESS))
                relay(client, upstream)
            }
        } catch (_: Exception) {
            writeSocksFailure(output, CONNECTION_REFUSED)
        }
    }

    private fun connect(host: String, port: Int): Socket =
        Socket().apply {
            connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            soTimeout = CLIENT_TIMEOUT_MS
        }

    private fun relay(client: Socket, upstream: Socket) {
        val clientToUpstream = workers.submit {
            runCatching {
                client.getInputStream().copyTo(
                    counted(upstream.getOutputStream(), proxyStats::recordFromClient),
                )
            }
            runCatching { upstream.shutdownOutput() }
        }
        runCatching {
            upstream.getInputStream().copyTo(
                counted(client.getOutputStream(), proxyStats::recordToClient),
            )
        }
        runCatching { client.shutdownOutput() }
        clientToUpstream.get()
    }

    private fun readHttpHeaders(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        var matched = 0
        while (output.size() < MAX_HEADER_SIZE) {
            val next = input.read()
            if (next < 0) return null
            output.write(next)
            matched = when {
                matched == 0 && next == '\r'.code -> 1
                matched == 1 && next == '\n'.code -> 2
                matched == 2 && next == '\r'.code -> 3
                matched == 3 && next == '\n'.code -> return output.toByteArray()
                next == '\r'.code -> 1
                else -> 0
            }
        }
        throw IllegalArgumentException("HTTP proxy headers exceed the size limit")
    }

    private fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            require(end > 1) { "Invalid IPv6 authority" }
            val host = authority.substring(1, end)
            val port = authority.substring(end + 1).removePrefix(":")
                .toIntOrNull() ?: defaultPort
            return host to port
        }
        val colon = authority.lastIndexOf(':')
        if (colon > 0 && authority.indexOf(':') == colon) {
            val port = authority.substring(colon + 1).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid proxy destination port")
            require(port in 1..65535) { "Invalid proxy destination port" }
            return authority.substring(0, colon) to port
        }
        return authority to defaultPort
    }

    private fun copyExactly(input: InputStream, output: OutputStream, count: Long) {
        var remaining = count
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IllegalArgumentException("Unexpected end of HTTP request body")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun counted(output: OutputStream, record: (Int) -> Unit): OutputStream =
        object : FilterOutputStream(output) {
            override fun write(value: Int) {
                out.write(value)
                record(1)
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                out.write(buffer, offset, length)
                record(length)
            }
        }

    private fun writeHttpError(output: OutputStream, code: Int, reason: String) {
        output.write(
            "HTTP/1.1 $code $reason\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1),
        )
    }

    private fun writeSocksFailure(output: OutputStream, code: Byte) {
        output.write(socksReply(code))
    }

    private fun socksReply(code: Byte): ByteArray =
        byteArrayOf(SOCKS_VERSION, code, 0, IPV4_TYPE.toByte(), 0, 0, 0, 0, 0, 0)

    private fun InputStream.readExact(size: Int): ByteArray? {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = read(bytes, offset, size - offset)
            if (read < 0) return null
            offset += read
        }
        return bytes
    }

    companion object {
        private const val HTTP_PORT = 8080
        private const val SOCKS_PORT = 1080
        private const val DEFAULT_HTTP_PORT = 80
        private const val DEFAULT_HTTPS_PORT = 443
        private const val CLIENT_TIMEOUT_MS = 60_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_SIZE = 16 * 1024
        private const val SOCKS_VERSION: Byte = 5
        private const val NO_AUTH_METHOD: Byte = 0
        private const val CONNECT_COMMAND: Byte = 1
        private const val IPV4_TYPE = 1
        private const val DOMAIN_TYPE = 3
        private const val IPV6_TYPE = 4
        private const val SUCCESS: Byte = 0
        private const val CONNECTION_REFUSED: Byte = 5
        private const val COMMAND_UNSUPPORTED: Byte = 7
        private const val ADDRESS_UNSUPPORTED: Byte = 8
    }
}
