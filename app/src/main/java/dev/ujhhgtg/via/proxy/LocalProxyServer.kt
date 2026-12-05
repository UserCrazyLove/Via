package dev.ujhhgtg.via.proxy

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * A loopback HTTP proxy that tunnels every connection through [upstream].
 *
 * Neither engine can authenticate against a proxy, so the app becomes the proxy itself and adds
 * the credentials here: a `Proxy-Authorization` header for an HTTP upstream, the RFC 1929
 * handshake for a SOCKS5 one.
 */
class LocalProxyServer(private val upstream: ProxyEndpoint) {
    private val clients = Collections.synchronizedSet(HashSet<Socket>())
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "ViaProxy").apply { isDaemon = true }
    }
    private var server: ServerSocket? = null

    /** Binds on loopback and starts accepting; returns the port the engine should be pointed at. */
    fun start(): Int {
        val socket = ServerSocket(0, BACKLOG, InetAddress.getByName(LOOPBACK))
        server = socket
        workers.execute { accept(socket) }
        Log.i(TAG, "Forwarding to ${upstream.display()} on $LOOPBACK:${socket.localPort}")
        return socket.localPort
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        synchronized(clients) { clients.toList() }.forEach { client -> runCatching { client.close() } }
        clients.clear()
        workers.shutdownNow()
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try { server.accept() } catch (error: IOException) { return }
            clients.add(client)
            try {
                workers.execute { serve(client) }
            } catch (error: RejectedExecutionException) {
                clients.remove(client)
                runCatching { client.close() }
                return
            }
        }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = CONNECT_TIMEOUT
            // Buffered, because the bytes it reads ahead belong to the tunnel that follows.
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val head = readHead(input) ?: return
            val request = head.substringBefore("\r\n").split(' ')
            if (request.size < 2) return refuse(output, "400 Bad Request")
            val target = request[1]
            if (request[0].equals("CONNECT", true)) tunnel(client, input, output, target)
            else forward(client, input, output, head, target)
        } catch (error: IOException) {
            Log.d(TAG, "Proxy connection failed", error)
        } finally {
            clients.remove(client)
            runCatching { client.close() }
        }
    }

    /** `CONNECT`: an opaque TLS or WebSocket tunnel through the upstream proxy. */
    private fun tunnel(client: Socket, input: InputStream, output: OutputStream, target: String) {
        val host = target.substringBeforeLast(':', target).trim('[', ']')
        val port = target.substringAfterLast(':', "").toIntOrNull() ?: 443
        val remote = openTunnel(host, port) ?: return refuse(output, "502 Bad Gateway")
        remote.use {
            client.soTimeout = 0
            output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
            relay(client, input, output, it)
        }
    }

    /** A plain HTTP request, which the engine sends in absolute form because it believes we are the proxy. */
    private fun forward(client: Socket, input: InputStream, output: OutputStream, head: String, target: String) {
        val uri = runCatching { URI(target) }.getOrNull()
        val host = uri?.host ?: return refuse(output, "400 Bad Request")
        val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
        if (upstream.isSocks) {
            // SOCKS5 tunnels raw bytes, so the request reaches the server exactly as written.
            val remote = openTunnel(host, port) ?: return refuse(output, "502 Bad Gateway")
            remote.use { socket ->
                client.soTimeout = 0
                socket.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1)); flush() }
                relay(client, input, output, socket)
            }
        } else {
            // The upstream proxy speaks HTTP, so pass the request on with our credentials attached.
            val socket = connect() ?: return refuse(output, "502 Bad Gateway")
            socket.use {
                client.soTimeout = 0
                it.soTimeout = 0
                it.getOutputStream().apply {
                    write(forwardedHead(head).toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
                relay(client, input, output, it)
            }
        }
    }

    /** Adds the credentials and asks for one response per connection, so a body ends the relay. */
    private fun forwardedHead(head: String): String {
        val builder = StringBuilder()
        head.split("\r\n").forEachIndexed { index, line ->
            when {
                index == 0 -> {
                    builder.append(line).append("\r\n")
                    authorization()?.let { builder.append(it) }
                    builder.append("Connection: close\r\n")
                }
                line.isEmpty() -> Unit
                line.substringBefore(':', "").trim().lowercase() in HOP_HEADERS -> Unit
                else -> builder.append(line).append("\r\n")
            }
        }
        return builder.append("\r\n").toString()
    }

    /** Copies both directions until either side closes; the request direction runs on its own thread. */
    private fun relay(client: Socket, input: InputStream, output: OutputStream, remote: Socket) {
        val upload = Thread({
            runCatching { copy(input, remote.getOutputStream()) }
            runCatching { remote.shutdownOutput() }
        }, "ViaProxyUpload").apply { isDaemon = true }
        upload.start()
        runCatching { copy(remote.getInputStream(), output) }
        runCatching { client.shutdownOutput() }
        upload.join(UPLOAD_JOIN)
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    /** Connects to [host]:[port] through the upstream proxy and returns the ready socket. */
    private fun openTunnel(host: String, port: Int): Socket? {
        val socket = connect() ?: return null
        return try {
            if (upstream.isSocks) socksHandshake(socket, host, port) else httpHandshake(socket, host, port)
            socket
        } catch (error: IOException) {
            Log.w(TAG, "Cannot reach $host:$port through ${upstream.display()}", error)
            runCatching { socket.close() }
            null
        }
    }

    private fun connect(): Socket? = try {
        val raw = Socket()
        raw.connect(InetSocketAddress(upstream.host, upstream.port), CONNECT_TIMEOUT)
        // An https proxy speaks the same HTTP protocol, only inside TLS.
        val socket = if (upstream.type == ProxyEndpoint.Type.HTTPS) {
            val factory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
            factory.createSocket(raw, upstream.host, upstream.port, true)
        } else {
            raw
        }
        socket.apply { soTimeout = CONNECT_TIMEOUT }
    } catch (error: IOException) {
        Log.w(TAG, "Cannot connect to ${upstream.display()}", error)
        null
    }

    private fun httpHandshake(socket: Socket, host: String, port: Int) {
        val target = if (host.contains(':')) "[$host]:$port" else "$host:$port"
        val request = buildString {
            append("CONNECT ").append(target).append(" HTTP/1.1\r\n")
            append("Host: ").append(target).append("\r\n")
            authorization()?.let { append(it) }
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.ISO_8859_1))
            flush()
        }
        val head = readHead(socket.getInputStream()) ?: throw IOException("The proxy closed the connection")
        val statusLine = head.substringBefore("\r\n")
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
        if (status == null || status !in 200..299) throw IOException("The proxy refused CONNECT: $statusLine")
        socket.soTimeout = 0
    }

    /** RFC 1928 greeting plus the optional RFC 1929 user name and password sub-negotiation. */
    private fun socksHandshake(socket: Socket, host: String, port: Int) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val user = upstream.username?.takeIf(String::isNotEmpty)
        val offers = if (user != null) byteArrayOf(0x00, 0x02) else byteArrayOf(0x00)
        output.write(byteArrayOf(0x05, offers.size.toByte()))
        output.write(offers)
        output.flush()
        val greeting = readFully(input, 2)
        if (greeting[0].toInt() != 0x05) throw IOException("Not a SOCKS5 proxy")
        when (greeting[1].toInt() and 0xFF) {
            0x00 -> Unit
            0x02 -> {
                val name = user ?: throw IOException("The proxy requires a user name and password")
                val password = upstream.password.orEmpty()
                val nameBytes = name.toByteArray(Charsets.UTF_8)
                val passwordBytes = password.toByteArray(Charsets.UTF_8)
                output.write(byteArrayOf(0x01, nameBytes.size.toByte(), *nameBytes, passwordBytes.size.toByte(), *passwordBytes))
                output.flush()
                if (readFully(input, 2)[1].toInt() != 0x00) throw IOException("The proxy rejected the credentials")
            }
            else -> throw IOException("The proxy accepted none of the offered authentication methods")
        }
        val hostBytes = host.toByteArray(Charsets.UTF_8)
        val request = ByteArrayOutputStream().apply {
            write(0x05); write(0x01); write(0x00); write(0x03); write(hostBytes.size)
            write(hostBytes)
            write(port shr 8); write(port and 0xFF)
        }
        output.write(request.toByteArray())
        output.flush()
        val reply = readFully(input, 4)
        val code = reply[1].toInt() and 0xFF
        if (code != 0x00) throw IOException("The proxy refused $host:$port (code $code)")
        val addressLength = when (reply[3].toInt() and 0xFF) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> readFully(input, 1)[0].toInt() and 0xFF
            else -> throw IOException("Unexpected SOCKS5 address type")
        }
        readFully(input, addressLength + 2)
        socket.soTimeout = 0
    }

    /** Reads a request or response head up to the blank line, without consuming what follows it. */
    private fun readHead(input: InputStream): String? {
        val head = ByteArrayOutputStream(512)
        var window = 0
        while (head.size() < MAX_HEAD) {
            val next = input.read()
            if (next < 0) return null
            head.write(next)
            window = (window shl 8) or next
            if (window == CRLFCRLF) return head.toString("ISO-8859-1")
        }
        return null
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val data = ByteArray(size)
        var read = 0
        while (read < size) {
            val count = input.read(data, read, size - read)
            if (count < 0) throw IOException("The proxy closed the connection")
            read += count
        }
        return data
    }

    /** `Proxy-Authorization: Basic …`, or null when the upstream needs no credentials. */
    private fun authorization(): String? {
        val user = upstream.username?.takeIf(String::isNotEmpty) ?: return null
        val token = Base64.getEncoder()
            .encodeToString("$user:${upstream.password.orEmpty()}".toByteArray(Charsets.UTF_8))
        return "Proxy-Authorization: Basic $token\r\n"
    }

    private fun refuse(output: OutputStream, status: String) {
        runCatching {
            output.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
    }

    private companion object {
        const val TAG = "ViaProxy"
        const val LOOPBACK = "127.0.0.1"
        const val BACKLOG = 64
        const val CONNECT_TIMEOUT = 15_000
        const val MAX_HEAD = 64 * 1024
        const val BUFFER = 16 * 1024
        const val UPLOAD_JOIN = 2_000L
        /** `\r\n\r\n` as one big-endian window; see [readHead]. */
        const val CRLFCRLF = 0x0D0A0D0A
        val HOP_HEADERS = setOf("connection", "proxy-connection", "keep-alive")
    }
}
