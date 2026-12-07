// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** An HTTP answer outside 2xx. [code] is the service's own error code when it sends one (OAuth's "error"). */
class XboxHttpException(val stage: String, val status: Int, val code: String?, body: String?) :
    Exception("$stage: HTTP $status${code?.let { " ($it)" } ?: ""}${body?.take(200)?.let { ": $it" } ?: ""}")

/**
 * The few HTTP calls the Xbox services need, on HttpURLConnection (no extra library). Never logs or
 * returns tokens in errors beyond the first 200 bytes of an error body, which carry none.
 */
internal object XboxHttp {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val TAG = "Kiwi360-Xbox"

    fun form(vararg fields: Pair<String, String>): String =
        fields.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }

    fun request(
        stage: String,
        url: String,
        method: String = "GET",
        body: String? = null,
        contentType: String = "application/json; charset=utf-8",
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 20_000,
    ): Pair<Int, String> {
        val started = SystemClock.elapsedRealtime()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", contentType)
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_BYTES) break
                }
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            // Stage, status and time only: never the URL's query or the body.
            Log.d(TAG, "HTTP $stage $status in ${SystemClock.elapsedRealtime() - started} ms")
            // No disconnect(): with the body read and closed, the connection goes back to the pool
            // and the next call to the same host skips the TLS handshake.
            return status to text
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }

    /** [request] that throws [XboxHttpException] outside 2xx and returns the body. */
    fun checked(
        stage: String,
        url: String,
        method: String = "GET",
        body: String? = null,
        contentType: String = "application/json; charset=utf-8",
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 20_000,
    ): String {
        val (status, text) = request(stage, url, method, body, contentType, headers, timeoutMs)
        if (status !in 200..299) {
            val code = runCatching { JSONObject(text).optString("error").takeIf { it.isNotBlank() } }.getOrNull()
            throw XboxHttpException(stage, status, code, text.takeIf { it.isNotBlank() })
        }
        return text
    }
}
