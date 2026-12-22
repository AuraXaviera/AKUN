package id.pribadi.akun.bridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import id.pribadi.akun.core.VaultRepository
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns `LocalServerSocket("akun_bridge_v1")` and bounded HTTP/1.1 POST /rpc framing
 * (max 1 MiB body, 5s read timeout, max 4 concurrent sockets), delegating auth/crypto/storage
 * to Rust `nativeHandleBridgeRpc`.
 */
class LocalRpcServer(
    private val repository: VaultRepository,
    private val onValidActivity: (vaultChanged: Boolean) -> Unit
) : Closeable {

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: LocalServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers: ExecutorService = ThreadPoolExecutor(
        MAX_CONCURRENT_SOCKETS,
        MAX_CONCURRENT_SOCKETS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_WAITING_SOCKETS)
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = LocalServerSocket(SOCKET_NAME)
        serverSocket = ss
        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    if (running.get()) SystemClock.sleep(100L)
                    continue
                }
                try {
                    if (!isAdbPeer(client)) {
                        client.close()
                        continue
                    }
                    workers.execute { handleClient(client) }
                } catch (_: Exception) {
                    // Queue full, shutting down, or the peer already left.
                    runCatching { client.close() }
                }
            }
        }, "akun-bridge-accept").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        // Closing a LocalServerSocket does not wake a blocked accept(), but shutdown does.
        runCatching { serverSocket?.let { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) } }
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers.shutdownNow()
    }

    /** Other apps can reach an abstract socket too. Only adbd (root or shell) may talk to it. */
    private fun isAdbPeer(client: LocalSocket): Boolean {
        val uid = client.peerCredentials.uid
        return uid == ROOT_UID || uid == Process.SHELL_UID
    }

    private fun handleClient(socket: LocalSocket) {
        socket.use { sock ->
            try {
                sock.soTimeout = READ_TIMEOUT_MS
                val input = BufferedInputStream(sock.inputStream)
                val output = sock.outputStream

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.trim().split(" ")
                if (parts.size < 2) {
                    writeHttp(output, 400, rpcErrorJson("INVALID_RPC_REQUEST", "Malformed HTTP request line."))
                    return
                }
                val method = parts[0]
                val path = parts[1]
                if (path != "/rpc") {
                    writeHttp(output, 404, rpcErrorJson("INVALID_RPC_REQUEST", "Path not found."))
                    return
                }
                if (method != "POST") {
                    writeHttp(output, 405, rpcErrorJson("INVALID_RPC_REQUEST", "Only POST /rpc is supported."))
                    return
                }

                val headers = HashMap<String, String>()
                var headerCount = 0
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    headerCount++
                    if (headerCount > 64) {
                        writeHttp(output, 400, rpcErrorJson("INVALID_RPC_REQUEST", "Too many HTTP headers."))
                        return
                    }
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull()
                if (contentLength == null || contentLength < 0) {
                    writeHttp(output, 411, rpcErrorJson("INVALID_RPC_REQUEST", "Content-Length header required."))
                    return
                }
                if (contentLength > MAX_BODY_BYTES) {
                    writeHttp(output, 413, rpcErrorJson("PAYLOAD_TOO_LARGE", "Request body exceeds 1 MiB limit."))
                    return
                }

                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val read = input.read(bodyBytes, offset, contentLength - offset)
                    if (read < 0) {
                        writeHttp(output, 400, rpcErrorJson("INVALID_RPC_REQUEST", "Truncated HTTP request body."))
                        return
                    }
                    offset += read
                }

                val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)
                val bodySha256 = sha256Hex(bodyBytes)
                val decryptedPeers = try {
                    repository.bridgeKeyManager.readDecryptedPeersJson()
                } catch (_: Exception) {
                    writeHttp(output, 500, rpcErrorJson("KEYSTORE_ERROR", "Paired PC list is unavailable. Try again."))
                    return
                }
                repository.autoLock.enforce()

                val bridgeCtx = JSONObject().apply {
                    put("client_id", headers["x-akun-client-id"] ?: "")
                    put("timestamp_utc", headers["x-akun-timestamp"]?.toLongOrNull() ?: 0L)
                    put("nonce", headers["x-akun-nonce"] ?: "")
                    put("signature_hex", headers["x-akun-signature"] ?: "")
                    put("body_sha256_hex", bodySha256)
                    put("decrypted_peers_json", decryptedPeers)
                    put("allow_secret_read_active", BridgeController.isSecretReadActive())
                    put("allow_secret_read_ttl_sec", BridgeController.secretReadRemainingSec())
                    put("now_utc_ms", repository.nowUtcMs())
                    put("local_date_iso", repository.localDateIso())
                    put("local_offset_minutes", repository.localOffsetMinutes())
                }

                val env = repository.handleBridgeRpc(bodyStr, bridgeCtx)
                if (env.ok && env.data != null) {
                    val httpStatus = env.data.optInt("http_status", 200)
                    val jsonRpcBody = env.data.optString("jsonrpc_body", "{}")
                    if (httpStatus == 200) {
                        onValidActivity(env.data.optBoolean("vault_changed", false))
                    }
                    writeHttp(output, httpStatus, jsonRpcBody)
                } else {
                    writeHttp(
                        output,
                        500,
                        rpcErrorJson(env.errorCode ?: "INTERNAL_ERROR", env.errorMessage ?: "Bridge error.")
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                baos.write(b)
                if (baos.size() > 8192) return null
            }
            b = input.read()
        }
        return baos.toString(StandardCharsets.UTF_8.name())
    }

    private fun writeHttp(output: OutputStream, status: Int, body: String) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            else -> "Internal Server Error"
        }
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun rpcErrorJson(code: String, message: String): String {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", JSONObject.NULL)
            put(
                "error",
                JSONObject().apply {
                    put("code", -32600)
                    put("message", message)
                    put("data", JSONObject().put("code", code).put("message", message))
                }
            )
        }.toString()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    companion object {
        private const val ROOT_UID = 0 // Process.ROOT_UID needs API 29
        const val SOCKET_NAME = "akun_bridge_v1"
        const val MAX_BODY_BYTES = 1_048_576 // 1 MiB
        const val READ_TIMEOUT_MS = 5_000
        const val MAX_CONCURRENT_SOCKETS = 4
        const val MAX_WAITING_SOCKETS = 16
    }
}
