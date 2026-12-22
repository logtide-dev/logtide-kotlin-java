package dev.logtide.sdk.transport

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val COMPRESS_OVER = 1024 * 1024
private const val MAX_REASON = 500L

/** One POST to an ingestion endpoint, its answer turned into a [SendOutcome]. */
class IngestHttp(
    private val url: String,
    private val apiKey: String,
    timeoutMs: Long = 30_000,
    /** Gzip bodies over 1 MiB; only for a route that decompresses them. */
    private val compress: Boolean = true,
) {

    private val client = OkHttpClient.Builder()
        // the whole call: a server that accepts and never answers is like one that is down
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    fun post(body: ByteArray): SendOutcome {
        val gzipped = compress && body.size > COMPRESS_OVER
        val request = Request.Builder()
            .url(url)
            .header("X-API-Key", apiKey)
            .apply { if (gzipped) header("Content-Encoding", "gzip") }
            .post((if (gzipped) gzip(body) else body).toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                when {
                    response.isSuccessful -> SendOutcome.Accepted()
                    code == 408 || code == 429 || code >= 500 -> SendOutcome.Retry(
                        response.header("Retry-After")?.toDoubleOrNull()?.let { (it * 1000).toLong() }
                            ?: response.headers.getDate("Retry-After")?.let { it.time - System.currentTimeMillis() }
                    )
                    code == 400 || code == 413 -> SendOutcome.Refused(code, reason(response))
                    else -> SendOutcome.Rejected(code, reason(response))
                }
            }
        } catch (e: IOException) {
            SendOutcome.Retry()
        }
    }

    /** What the server says about a refusal. */
    private fun reason(response: Response): String? =
        runCatching { response.peekBody(MAX_REASON).string().ifBlank { null } }.getOrNull()

    fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun gzip(body: ByteArray): ByteArray {
        val out = Buffer()
        GzipSink(out).buffer().use { it.write(body) }
        return out.readByteArray()
    }
}
