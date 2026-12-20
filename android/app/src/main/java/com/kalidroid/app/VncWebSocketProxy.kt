package com.kalidroid.app

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class VncWebSocketProxy(
    private val webRoot: File,
    private val listenPort: Int = 6080,
    private val vncHost: String = "127.0.0.1",
    private val vncPort: Int = 5901
) {
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val activeSockets = Collections.synchronizedSet(HashSet<Socket>())

    fun isRunning(): Boolean = running && serverSocket?.isClosed == false

    @Synchronized
    fun start() {
        if (isRunning()) return
        running = true
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort))
        }
        serverSocket = ss

        thread(isDaemon = true, name = "kalidroid-vnc-proxy") {
            while (running && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    thread(isDaemon = true, name = "kalidroid-vnc-conn") {
                        handleClient(client)
                    }
                } catch (_: Throwable) {
                    if (!running) break
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        val snapshot = synchronized(activeSockets) { activeSockets.toList() }
        for (s in snapshot) {
            runCatching { s.close() }
        }
        activeSockets.clear()
    }

    private fun handleClient(client: Socket) {
        activeSockets.add(client)
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            val rawIn = BufferedInputStream(client.getInputStream(), 16384)
            val rawOut = client.getOutputStream()

            val headers = readHttpHeaders(rawIn) ?: return
            val requestLine = headers.firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val rawPath = parts[1].substringBefore("?")

            val headerMap = HashMap<String, String>()
            for (i in 1 until headers.size) {
                val idx = headers[i].indexOf(':')
                if (idx > 0) {
                    headerMap[headers[i].substring(0, idx).trim().lowercase()] =
                        headers[i].substring(idx + 1).trim()
                }
            }

            if (headerMap["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                val wsKey = headerMap["sec-websocket-key"] ?: return
                val subProto = headerMap["sec-websocket-protocol"]
                bridgeWebSocket(client, rawIn, rawOut, wsKey, subProto)
            } else {
                serveStaticFile(rawOut, rawPath)
            }
        } catch (_: Throwable) {
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
        }
    }

    private fun readHttpHeaders(inp: InputStream): List<String>? {
        val lines = ArrayList<String>()
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val line = sb.toString().trimEnd('\r')
                sb.setLength(0)
                if (line.isEmpty()) break
                lines.add(line)
                if (lines.size > 64) return null
            } else {
                sb.append(b.toChar())
                if (sb.length > 8192) return null
            }
        }
        return lines
    }

    private fun serveStaticFile(out: OutputStream, reqPath: String) {
        val clean = reqPath.trimStart('/').ifEmpty { "kalidroid.html" }
        val target = File(webRoot, clean).canonicalFile
        val rootCanon = webRoot.canonicalFile
        if (!target.path.startsWith(rootCanon.path) || !target.isFile) {
            val msg = "Not Found".toByteArray()
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(msg)
            out.flush()
            return
        }
        val bytes = target.readBytes()
        val mime = when (target.extension.lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "js", "mjs" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "png" -> "image/png"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "woff2" -> "font/woff2"
            else -> "application/octet-stream"
        }
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun connectVncWithRetry(): Socket {
        var lastErr: Throwable? = null
        for (attempt in 0 until 15) {
            if (!running) break
            try {
                return Socket().apply {
                    tcpNoDelay = true
                    keepAlive = true
                    connect(InetSocketAddress(vncHost, vncPort), 1500)
                }
            } catch (t: Throwable) {
                lastErr = t
                if (attempt < 14) Thread.sleep(200)
            }
        }
        throw lastErr ?: java.io.IOException("Unable to connect to VNC $vncHost:$vncPort")
    }

    private fun bridgeWebSocket(
        wsSocket: Socket,
        wsIn: InputStream,
        wsOut: OutputStream,
        wsKey: String,
        subProto: String?
    ) {
        val vncSocket = connectVncWithRetry()
        activeSockets.add(vncSocket)
        val stopLatch = CountDownLatch(1)

        val acceptRaw = (wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.US_ASCII)
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(acceptRaw))

        val resp = StringBuilder()
            .append("HTTP/1.1 101 Switching Protocols\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Accept: ").append(accept).append("\r\n")
        if (!subProto.isNullOrBlank()) {
            val chosen = subProto.split(",").first().trim()
            if (chosen.isNotEmpty()) {
                resp.append("Sec-WebSocket-Protocol: ").append(chosen).append("\r\n")
            }
        }
        resp.append("\r\n")
        wsOut.write(resp.toString().toByteArray(StandardCharsets.US_ASCII))
        wsOut.flush()

        val vncIn = vncSocket.getInputStream()
        val vncOut = vncSocket.getOutputStream()
        val wsWriteLock = Any()

        val pingThread = thread(isDaemon = true, name = "kalidroid-vnc-ping") {
            try {
                while (running && !wsSocket.isClosed && !vncSocket.isClosed) {
                    if (stopLatch.await(20, TimeUnit.SECONDS)) break
                    if (!running || wsSocket.isClosed || vncSocket.isClosed) break
                    synchronized(wsWriteLock) {
                        writeWsFrame(wsOut, 0x9, ByteArray(0), 0)
                    }
                }
            } catch (_: Throwable) {
                runCatching { wsSocket.close() }
                runCatching { vncSocket.close() }
            }
        }

        val t = thread(isDaemon = true, name = "kalidroid-vnc-tcp2ws") {
            try {
                val buf = ByteArray(32768)
                while (true) {
                    val n = vncIn.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    synchronized(wsWriteLock) {
                        writeWsFrame(wsOut, 0x2, buf, n)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                stopLatch.countDown()
                runCatching { wsSocket.close() }
                runCatching { vncSocket.close() }
            }
        }

        try {
            val din = DataInputStream(wsIn)
            while (true) {
                val b0 = din.read()
                if (b0 < 0) break
                val b1 = din.read()
                if (b1 < 0) break
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()
                if (payloadLen == 126L) {
                    payloadLen = din.readUnsignedShort().toLong()
                } else if (payloadLen == 127L) {
                    payloadLen = din.readLong()
                }
                if (payloadLen < 0 || payloadLen > 16L * 1024L * 1024L) break

                val maskKey = if (masked) ByteArray(4).also { din.readFully(it) } else null
                val payload = ByteArray(payloadLen.toInt())
                if (payload.isNotEmpty()) din.readFully(payload)
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor (maskKey[i and 3].toInt() and 0xFF)).toByte()
                    }
                }

                when (opcode) {
                    0x8 -> { // Close
                        synchronized(wsWriteLock) {
                            runCatching { writeWsFrame(wsOut, 0x8, ByteArray(0), 0) }
                        }
                        break
                    }
                    0x9 -> { // Ping -> Pong
                        synchronized(wsWriteLock) {
                            runCatching { writeWsFrame(wsOut, 0xA, payload, payload.size) }
                        }
                    }
                    0x1, 0x2, 0x0 -> {
                        if (payload.isNotEmpty()) {
                            vncOut.write(payload)
                            vncOut.flush()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            stopLatch.countDown()
            activeSockets.remove(vncSocket)
            runCatching { vncSocket.close() }
            runCatching { wsSocket.close() }
            t.join(500)
            pingThread.join(500)
        }
    }

    private fun writeWsFrame(out: OutputStream, opcode: Int, data: ByteArray, len: Int) {
        val frame = ByteArrayOutputStream(len + 10)
        frame.write(0x80 or (opcode and 0x0F))
        when {
            len <= 125 -> frame.write(len)
            len <= 65535 -> {
                frame.write(126)
                frame.write((len ushr 8) and 0xFF)
                frame.write(len and 0xFF)
            }
            else -> {
                frame.write(127)
                for (shift in 56 downTo 0 step 8) {
                    frame.write(((len.toLong() ushr shift) and 0xFFL).toInt())
                }
            }
        }
        if (len > 0) frame.write(data, 0, len)
        out.write(frame.toByteArray())
        out.flush()
    }
}
