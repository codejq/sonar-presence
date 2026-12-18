package com.sonarpresence.web

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Small blocking HTTP/1.1 server (one request per connection) on all network interfaces. */
class WebServer(private val api: WebApi, private val log: (String) -> Unit = {}) {
    @Volatile private var socket: ServerSocket? = null
    private var pool: ExecutorService? = null
    private var acceptor: Thread? = null

    val isRunning get() = socket?.isClosed == false
    val port get() = socket?.localPort ?: -1

    /** Starts listening. Throws if the port is taken. */
    @Synchronized
    fun start(port: Int) {
        if (isRunning) return
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        socket = s
        val workers = Executors.newFixedThreadPool(4) { r -> Thread(r, "web-worker").apply { isDaemon = true } }
        pool = workers
        acceptor = Thread({
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (e: SocketException) {
                    break
                } catch (e: Exception) {
                    log("accept failed: $e"); continue
                }
                try {
                    workers.execute { serve(c) }
                } catch (e: Exception) {
                    runCatching { c.close() }
                }
            }
        }, "web-accept").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        runCatching { socket?.close() }
        socket = null
        pool?.shutdownNow()
        pool?.awaitTermination(1, TimeUnit.SECONDS)
        pool = null
        acceptor = null
    }

    private fun serve(c: Socket) {
        c.use { sock ->
            try {
                sock.soTimeout = 15_000
                val input = BufferedInputStream(sock.getInputStream())
                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                val req = try {
                    HttpCodec.read(input) ?: return
                } catch (e: BadRequest) {
                    HttpCodec.write(out, HttpResponse.error(400, e.message ?: "bad request"))
                    return
                }
                val resp = try {
                    api.handle(req)
                } catch (e: Exception) {
                    log("handler failed for ${req.method} ${req.path}: $e")
                    HttpResponse.error(500, "internal error")
                }
                HttpCodec.write(out, resp, headOnly = req.method == "HEAD")
            } catch (e: Exception) {
                // client went away or timed out
            }
        }
    }
}
