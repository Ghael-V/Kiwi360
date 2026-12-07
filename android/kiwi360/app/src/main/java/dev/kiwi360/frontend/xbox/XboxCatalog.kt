// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Names and covers of the cloud games, from the store catalog the Xbox web client reads
 * (`catalog.gamepass.com`, hydration "RemoteHighSapphire0", as Greenlight does). The owner allowed
 * these covers for the cloud section: they come from the service the user plays on, not from a
 * third party (docs/XBOX_CLOUD_REMOTE.md §10).
 */
object XboxCatalog {
    data class Product(val name: String?, val tileUrl: String?, val posterUrl: String?)

    /** The products of [productIds], by product id; missing ones are left out. */
    suspend fun products(productIds: Collection<String>): Map<String, Product> = withContext(Dispatchers.IO) {
        val locale = Locale.getDefault()
        val market = locale.country.takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "US"
        val language = locale.toLanguageTag()
        val out = mutableMapOf<String, Product>()
        for (chunk in productIds.filter { it.matches(Regex("[A-Za-z0-9]{12}")) }.distinct().chunked(100)) {
            val body = JSONObject().put("Products", JSONArray(chunk)).toString()
            val text = runCatching {
                XboxHttp.checked(
                    "CATALOG", "$PRODUCTS_URL?market=$market&language=$language&hydration=RemoteHighSapphire0",
                    "POST", body,
                    // The catalog answers only to a named calling app; these are the web client's.
                    headers = mapOf("ms-cv" to "0", "calling-app-name" to "Xbox Cloud Gaming Web", "calling-app-version" to "21.0.0"),
                )
            }.onFailure { Log.w(TAG, "Catalog: ${it.message}") }.getOrNull() ?: continue
            val products = JSONObject(text).optJSONObject("Products") ?: continue
            for (id in chunk) {
                val p = products.optJSONObject(id) ?: continue
                out[id] = Product(
                    p.optString("ProductTitle").takeIf { it.isNotBlank() },
                    imageUrl(p.optJSONObject("Image_Tile")),
                    imageUrl(p.optJSONObject("Image_Poster")),
                )
            }
        }
        out
    }

    /** Only the store's image hosts, over https. */
    private fun imageUrl(image: JSONObject?): String? {
        val raw = image?.optString("URL")?.takeIf { it.isNotBlank() } ?: return null
        val url = if (raw.startsWith("//")) "https:$raw" else raw
        val host = runCatching { URL(url).host }.getOrNull() ?: return null
        return url.takeIf { it.startsWith("https://") && (host.endsWith(".s-microsoft.com") || host.endsWith(".microsoft.com")) }
    }

    /** The cover at [url], downloaded once into the app's cache; null if it can't be had. */
    suspend fun cachedImage(context: Context, url: String, width: Int = 400): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "xbox_covers").apply { mkdirs() }
        val name = MessageDigest.getInstance("SHA-1").digest("$url@$width".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = File(dir, "$name.img")
        if (file.length() > 0) return@withContext file
        runCatching {
            // The store's image service scales on request.
            val sized = if ('?' in url) "$url&w=$width" else "$url?w=$width"
            val connection = (URL(sized).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = true
            }
            try {
                if (connection.responseCode !in 200..299) return@runCatching null
                val tmp = File(dir, "$name.tmp")
                connection.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > MAX_IMAGE_BYTES) return@runCatching null
                            output.write(buffer, 0, n)
                        }
                    }
                }
                if (tmp.renameTo(file)) file else null
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    private const val TAG = "Kiwi360-Xbox"
    private const val PRODUCTS_URL = "https://catalog.gamepass.com/v3/products"
    private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
}
