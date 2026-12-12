package com.kalidroid.app

import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread

class PtyWebSocketServer(
    private val kaliEnv: KaliEnv,
    port: Int = 7681
) : WebSocketServer(InetSocketAddress("127.0.0.1", port)) {

    private val clients = CopyOnWriteArraySet<WebSocket>()
    private val scrollbackLock = Any()
    private val scrollback = ByteArray(65536)
    private var scrollbackLen = 0

    @Volatile
    private var ptyPid = -1

    @Volatile
    private var ptyFd = -1

    @Volatile
    private var cols = 80

    @Volatile
    private var rows = 24

    init {
        isReuseAddr = true
        isTcpNoDelay = true
    }

    @Synchronized
    fun ensureShellRunning() {
        if (ptyPid > 0 && ptyFd >= 0) return
        val args = kaliEnv.buildProotShellArgs()
        val env = kaliEnv.hostEnv()
        val pair = KaliPty.startProcess(
            kaliEnv.prootBin,
            args,
            env,
            kaliEnv.homeDir.absolutePath,
            cols,
            rows
        ) ?: return

        ptyPid = pair[0]
        ptyFd = pair[1]

        val activePid = ptyPid
        val activeFd = ptyFd

        thread(isDaemon = true, name = "kali-pty-reader") {
            val buf = ByteArray(4096)
            while (ptyPid == activePid && ptyFd == activeFd) {
                val n = KaliPty.readFd(activeFd, buf)
                if (n < 0) break
                if (n == 0) {
                    Thread.sleep(15)
                    continue
                }
                val chunk = buf.copyOf(n)
                appendScrollback(chunk)
                for (c in clients) {
                    if (c.isOpen) {
                        runCatching { c.send(ByteBuffer.wrap(chunk)) }
                    }
                }
            }
            KaliPty.waitFor(activePid)
            if (ptyPid == activePid) {
                ptyPid = -1
                ptyFd = -1
                val msg = "\r\n[kali shell exited — nhấn Reset Shell để mở lại]\r\n".toByteArray(StandardCharsets.UTF_8)
                appendScrollback(msg)
                for (c in clients) {
                    if (c.isOpen) runCatching { c.send(ByteBuffer.wrap(msg)) }
                }
            }
        }
    }

    @Synchronized
    fun restartShell() {
        val oldPid = ptyPid
        val oldFd = ptyFd
        ptyPid = -1
        ptyFd = -1
        if (oldPid > 0 || oldFd >= 0) {
            KaliPty.closeSession(oldPid, oldFd)
        }
        synchronized(scrollbackLock) {
            scrollbackLen = 0
        }
        ensureShellRunning()
    }

    fun sendInput(text: String) {
        ensureShellRunning()
        val fd = ptyFd
        if (fd >= 0) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            KaliPty.writeFd(fd, bytes, bytes.size)
        }
    }

    private fun appendScrollback(chunk: ByteArray) {
        synchronized(scrollbackLock) {
            if (chunk.size >= scrollback.size) {
                System.arraycopy(chunk, chunk.size - scrollback.size, scrollback, 0, scrollback.size)
                scrollbackLen = scrollback.size
                return
            }
            val overflow = scrollbackLen + chunk.size - scrollback.size
            if (overflow > 0) {
                System.arraycopy(scrollback, overflow, scrollback, 0, scrollbackLen - overflow)
                scrollbackLen -= overflow
            }
            System.arraycopy(chunk, 0, scrollback, scrollbackLen, chunk.size)
            scrollbackLen += chunk.size
        }
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        clients.add(conn)
        ensureShellRunning()
        val snapshot = synchronized(scrollbackLock) {
            if (scrollbackLen > 0) scrollback.copyOf(scrollbackLen) else null
        }
        if (snapshot != null) {
            runCatching { conn.send(ByteBuffer.wrap(snapshot)) }
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        clients.remove(conn)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        runCatching {
            val json = JSONObject(message)
            when (json.optString("type")) {
                "input" -> sendInput(json.optString("data"))
                "resize" -> {
                    val c = json.optInt("cols", 80).coerceIn(20, 400)
                    val r = json.optInt("rows", 24).coerceIn(10, 200)
                    cols = c
                    rows = r
                    if (ptyFd >= 0) KaliPty.setWindowSize(ptyFd, c, r)
                }
            }
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception?) {
        // Ignored; WebView handles reconnect automatically
    }

    override fun onStart() {
        // Server ready
    }

    fun shutdown() {
        val oldPid = ptyPid
        val oldFd = ptyFd
        ptyPid = -1
        ptyFd = -1
        if (oldPid > 0 || oldFd >= 0) {
            KaliPty.closeSession(oldPid, oldFd)
        }
        runCatching { stop(500) }
    }
}
