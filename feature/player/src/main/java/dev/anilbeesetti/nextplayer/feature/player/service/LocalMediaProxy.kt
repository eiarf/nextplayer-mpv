package dev.anilbeesetti.nextplayer.feature.player.service

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Serves Media3 [DataSource] URIs (such as `smb://`, `ftp://`, `sftp://`, `webdav://`)
 * over localhost HTTP/1.1 with byte-range seeking so libmpv can stream and seek them natively.
 */
@OptIn(UnstableApi::class)
internal class LocalMediaProxy(private val dataSourceFactory: DataSource.Factory) : Closeable {

    private val lock = Any()
    private val registeredUris = ConcurrentHashMap<String, Uri>()
    private val idByUri = ConcurrentHashMap<Uri, String>()
    private val totalSizeByUri = ConcurrentHashMap<Uri, Long>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var closed = false

    fun urlFor(uri: Uri): String {
        val port = ensureStarted()
        val id = idByUri.computeIfAbsent(uri) {
            val token = UUID.randomUUID().toString()
            registeredUris[token] = uri
            token
        }
        return "http://127.0.0.1:$port/stream?id=$id"
    }

    private fun ensureStarted(): Int {
        serverSocket?.takeIf { !it.isClosed }?.let { return it.localPort }
        synchronized(lock) {
            check(!closed) { "LocalMediaProxy is closed" }
            serverSocket?.takeIf { !it.isClosed }?.let { return it.localPort }

            val socket = ServerSocket(
                0,
                16,
                InetAddress.getByName("127.0.0.1"),
            )
            val pool = Executors.newCachedThreadPool()
            serverSocket = socket
            executor = pool
            acceptThread = Thread(
                {
                    while (!closed && !socket.isClosed) {
                        try {
                            val client = socket.accept()
                            pool.execute { handleClient(client) }
                        } catch (_: IOException) {
                            break
                        }
                    }
                },
                "MpvLocalMediaProxy",
            ).apply {
                isDaemon = true
                start()
            }
            return socket.localPort
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val output = BufferedOutputStream(client.getOutputStream())

                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val target = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(
                            0,
                            colon,
                        ).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                if (method != "GET" && method != "HEAD") {
                    writeSimpleResponse(
                        output,
                        405,
                        "Method Not Allowed",
                    )
                    return
                }

                val parsedTarget = Uri.parse("http://127.0.0.1$target")
                val id = parsedTarget.getQueryParameter("id")
                val sourceUri = id?.let { registeredUris[it] }
                if (sourceUri == null) {
                    writeSimpleResponse(
                        output,
                        404,
                        "Not Found",
                    )
                    return
                }

                serveMedia(
                    uri = sourceUri,
                    isHead = method == "HEAD",
                    rangeHeader = headers["range"],
                    output = output,
                )
            } catch (_: IOException) {
                // Client disconnected (common when mpv cancels/seeks)
            }
        }
    }

    private fun serveMedia(
        uri: Uri,
        isHead: Boolean,
        rangeHeader: String?,
        output: BufferedOutputStream,
    ) {
        val dataSource = dataSourceFactory.createDataSource()
        try {
            val requestedRange = parseRangeHeader(rangeHeader)
            if (rangeHeader != null && requestedRange == null) {
                writeSimpleResponse(
                    output,
                    416,
                    "Range Not Satisfiable",
                )
                return
            }

            val startPosition = requestedRange?.first ?: 0L
            val requestedEnd = requestedRange?.second
            val cachedTotalSize = totalSizeByUri[uri]
            if (cachedTotalSize != null && startPosition >= cachedTotalSize) {
                writeSimpleResponse(
                    output,
                    416,
                    "Range Not Satisfiable",
                )
                return
            }

            val requestedLength = if (requestedEnd != null && cachedTotalSize != null) {
                val clampedEnd = requestedEnd.coerceAtMost(cachedTotalSize - 1)
                (clampedEnd - startPosition + 1).coerceAtLeast(1L)
            } else {
                C.LENGTH_UNSET.toLong()
            }

            val dataSpec = DataSpec.Builder()
                .setUri(uri)
                .setPosition(startPosition)
                .setLength(requestedLength)
                .build()

            val openedBytes = try {
                dataSource.open(dataSpec)
            } catch (_: EOFException) {
                writeSimpleResponse(
                    output,
                    416,
                    "Range Not Satisfiable",
                )
                return
            }

            val knownOpenedLength = openedBytes.takeIf { it != C.LENGTH_UNSET.toLong() && it >= 0 }
            val resolvedTotalSize = cachedTotalSize ?: knownOpenedLength?.let { openLen ->
                if (requestedLength == C.LENGTH_UNSET.toLong()) {
                    val computed = startPosition + openLen
                    totalSizeByUri.putIfAbsent(
                        uri,
                        computed,
                    )
                    computed
                } else {
                    null
                }
            }

            if (requestedRange != null && knownOpenedLength == 0L) {
                writeSimpleResponse(
                    output,
                    416,
                    "Range Not Satisfiable",
                )
                return
            }

            val sliceLength: Long? = when {
                requestedRange == null -> knownOpenedLength

                requestedEnd != null && resolvedTotalSize != null -> {
                    val clampedEnd = requestedEnd.coerceAtMost(resolvedTotalSize - 1)
                    (clampedEnd - startPosition + 1).coerceAtLeast(1L)
                }

                requestedEnd != null -> (requestedEnd - startPosition + 1).coerceAtLeast(1L)

                knownOpenedLength != null -> knownOpenedLength

                else -> null
            }
            val effectiveLength = if (sliceLength != null && knownOpenedLength != null) {
                minOf(
                    sliceLength,
                    knownOpenedLength,
                )
            } else {
                sliceLength
            }

            val responseHeader = buildString {
                if (requestedRange != null && effectiveLength != null) {
                    val endByte = (startPosition + effectiveLength - 1).coerceAtLeast(startPosition)
                    val totalHeader = resolvedTotalSize?.toString() ?: "*"
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $startPosition-$endByte/$totalHeader\r\n")
                    append("Content-Length: $effectiveLength\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                    if (effectiveLength != null) {
                        append("Content-Length: $effectiveLength\r\n")
                    }
                }
                append("Content-Type: application/octet-stream\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(responseHeader.toByteArray(Charsets.US_ASCII))
            output.flush()

            if (isHead) return

            var remaining = if (requestedRange != null && requestedEnd != null) {
                effectiveLength
            } else {
                null
            }
            val buffer = ByteArray(BUFFER_SIZE)
            while (!closed) {
                if (remaining == 0L) break
                val maxRead = if (remaining != null && remaining < buffer.size) {
                    remaining.toInt()
                } else {
                    buffer.size
                }
                val read = dataSource.read(
                    buffer,
                    0,
                    maxRead,
                )
                if (read == C.RESULT_END_OF_INPUT || read < 0) break
                if (read > 0) {
                    output.write(
                        buffer,
                        0,
                        read,
                    )
                    if (remaining != null) {
                        remaining -= read
                    }
                }
            }
            output.flush()
        } finally {
            runCatching { dataSource.close() }
        }
    }

    private fun parseRangeHeader(header: String?): Pair<Long, Long?>? {
        if (header == null) return null
        val trimmed = header.trim()
        if (!trimmed.startsWith(
                "bytes=",
                ignoreCase = true,
            )
        ) {
            return null
        }
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash <= 0) return null
        val start = spec.substring(
            0,
            dash,
        ).toLongOrNull() ?: return null
        val endPart = spec.substring(dash + 1)
        val end = if (endPart.isEmpty()) null else endPart.toLongOrNull() ?: return null
        if (start < 0 || (end != null && end < start)) return null
        return start to end
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun writeSimpleResponse(output: BufferedOutputStream, code: Int, reason: String) {
        val resp = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(resp.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            runCatching { serverSocket?.close() }
            serverSocket = null
            executor?.shutdownNow()
            executor = null
            acceptThread = null
            registeredUris.clear()
            idByUri.clear()
            totalSizeByUri.clear()
        }
    }

    private companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val SOCKET_TIMEOUT_MS = 30_000
    }
}
