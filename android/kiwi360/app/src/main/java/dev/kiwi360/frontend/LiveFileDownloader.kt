// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the files games kept on Xbox Live for the emulator, from the public archive the
 * build's index names. The emulator checks their size and SHA-1.
 */
object LiveFileDownloader {
    private const val TAG = "LiveFileDownloader"
    private const val HOST = "raw.githubusercontent.com"
    private const val MAX_BYTES = 64 * 1024 * 1024

    /** Blocks. Null if it can't be downloaded. */
    @JvmStatic
    fun download(address: String): ByteArray? = try {
        get(URL(address))
    } catch (e: IOException) {
        Log.w(TAG, "$address: $e")
        null
    }

    private fun get(url: URL): ByteArray {
        if (url.protocol != "https" || url.host != HOST) throw IOException("not the archive")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            // A generic client name: no user or device details leave the device.
            connection.setRequestProperty("User-Agent", "Kiwi360")
            if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
            return connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > MAX_BYTES) throw IOException("too large")
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }
}
