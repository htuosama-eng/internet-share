package com.osama.netshare

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * خادم بروكسي HTTP بسيط: كل أجهزة الضيوف تمر عبره، فيُحسب استهلاك كل جهاز
 * حسب عنوان IP، وتُقطع اتصالات الجهاز الذي تجاوز حصته أو تم حظره.
 * يدعم CONNECT (لـ HTTPS) وطلبات HTTP العادية.
 */
class ProxyServer(
    private val port: Int,
    private val listener: TrafficListener
) {

    interface TrafficListener {
        fun onBytes(ip: String, bytes: Long)
        fun isAllowed(ip: String): Boolean
    }

    @Volatile
    var running: Boolean = false
        private set

    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        server = ServerSocket(port)
        running = true
        acceptThread = Thread({
            while (running) {
                try {
                    val client = server?.accept() ?: break
                    pool.execute { handle(client) }
                } catch (_: Exception) {
                    break
                }
            }
        }, "proxy-accept").apply { start() }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        pool.shutdownNow()
        acceptThread?.interrupt()
    }

    private fun handle(client: Socket) {
        val clientIp = client.inetAddress?.hostAddress ?: "?"
        try {
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val output = client.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }

            if (!listener.isAllowed(clientIp)) {
                writeLine(output, "HTTP/1.1 403 Forbidden")
                writeLine(output, "Content-Length: 0")
                writeLine(output, "Connection: close")
                writeLine(output, "")
                return
            }

            if (method == "CONNECT") {
                handleConnect(client, clientIp, input, output, target)
            } else {
                handleHttp(client, clientIp, input, output, method, target, headers)
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun handleConnect(
        client: Socket, clientIp: String,
        clientIn: InputStream, clientOut: OutputStream, target: String
    ) {
        val hostPort = target.split(":")
        val host = hostPort.getOrNull(0) ?: return
        val port = hostPort.getOrNull(1)?.toIntOrNull() ?: 443
        val origin = Socket()
        try {
            origin.connect(InetSocketAddress(host, port), 10_000)
            origin.soTimeout = 30_000
            writeLine(clientOut, "HTTP/1.1 200 Connection Established")
            writeLine(clientOut, "")
            clientOut.flush()
            relayBoth(client, origin, clientIp)
        } catch (_: Exception) {
            try {
                writeLine(clientOut, "HTTP/1.1 502 Bad Gateway")
                writeLine(clientOut, "Content-Length: 0")
                writeLine(clientOut, "")
            } catch (_: Exception) {}
        } finally {
            try { origin.close() } catch (_: Exception) {}
        }
    }

    private fun handleHttp(
        client: Socket, clientIp: String,
        clientIn: InputStream, clientOut: OutputStream,
        method: String, target: String, headers: Map<String, String>
    ) {
        val uri: URI = try {
            if (target.startsWith("http://") || target.startsWith("https://")) URI(target)
            else URI("http://" + (headers["host"] ?: "") + target)
        } catch (_: Exception) { return }
        val host = uri.host ?: return
        val port = if (uri.port > 0) uri.port else 80
        var path = uri.rawPath?.ifEmpty { "/" } ?: "/"
        if (uri.rawQuery != null) path += "?" + uri.rawQuery

        val origin = Socket()
        try {
            origin.connect(InetSocketAddress(host, port), 10_000)
            origin.soTimeout = 30_000
            val out = origin.getOutputStream()
            val head = StringBuilder()
            head.append(method).append(" ").append(path).append(" HTTP/1.1\r\n")
            head.append("Host: ").append(host)
            if (port != 80) head.append(":").append(port)
            head.append("\r\n")
            for ((k, v) in headers) {
                if (k == "host" || k == "proxy-connection" || k == "proxy-authorization" || k == "connection") continue
                head.append(k).append(": ").append(v).append("\r\n")
            }
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.UTF_8))
            out.flush()

            // تمرير جسم الطلب إن وجد (Content-Length فقط).
            val len = headers["content-length"]?.toLongOrNull() ?: 0L
            if (len > 0) {
                copyExact(clientIn, out, len, clientIp)
            }

            // تمرير الرد حتى إغلاق الخادم.
            val originIn = origin.getInputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = try { originIn.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
                listener.onBytes(clientIp, n.toLong())
            }
        } catch (_: Exception) {
            try {
                writeLine(clientOut, "HTTP/1.1 502 Bad Gateway")
                writeLine(clientOut, "Content-Length: 0")
                writeLine(clientOut, "")
            } catch (_: Exception) {}
        } finally {
            try { origin.close() } catch (_: Exception) {}
        }
    }

    /** يمرّر البيانات في الاتجاهين مع عدّ البايتات وفحص الحصة. */
    private fun relayBoth(a: Socket, b: Socket, clientIp: String) {
        val done = AtomicBoolean(false)
        val t1 = Thread({
            relayOne(a, b, clientIp, done)
            done.set(true)
            try { b.close() } catch (_: Exception) {}
            try { a.close() } catch (_: Exception) {}
        }, "relay-up")
        val t2 = Thread({
            relayOne(b, a, clientIp, done)
            done.set(true)
            try { a.close() } catch (_: Exception) {}
            try { b.close() } catch (_: Exception) {}
        }, "relay-down")
        t1.start()
        t2.start()
        try { t1.join() } catch (_: Exception) {}
        try { t2.join(1000) } catch (_: Exception) {}
    }

    private fun relayOne(from: Socket, to: Socket, clientIp: String, done: AtomicBoolean) {
        val buf = ByteArray(8192)
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            while (!done.get()) {
                val n = try { input.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
                listener.onBytes(clientIp, n.toLong())
                if (!listener.isAllowed(clientIp)) break
            }
        } catch (_: Exception) {
        }
    }

    private fun copyExact(input: InputStream, output: OutputStream, total: Long, clientIp: String) {
        var remaining = total
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = try { input.read(buf, 0, want) } catch (_: Exception) { -1 }
            if (n <= 0) break
            output.write(buf, 0, n)
            output.flush()
            listener.onBytes(clientIp, n.toLong())
            remaining -= n
        }
    }

    /** قراءة سطر واحد حتى \n مع تجاهل \r — دون تخزين زائد يعيق البث. */
    private fun readLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = try { input.read() } catch (_: Exception) { -1 }
            if (b == -1) return if (baos.size() == 0) null else baos.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 65536) break
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun writeLine(output: OutputStream, line: String) {
        output.write((line + "\r\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }
}
