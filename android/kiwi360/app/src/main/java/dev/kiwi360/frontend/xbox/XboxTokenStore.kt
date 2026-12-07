// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Microsoft account's tokens, only on this device: a file encrypted with an AES-GCM key that
 * lives in the Android Keystore (never leaves it, never in backups; the app has allowBackup off).
 * Only the refresh token and the current access token are kept; the Xbox tokens are made again
 * from them when needed.
 */
internal class XboxTokenStore(context: Context) {
    data class Tokens(val accessToken: String, val refreshToken: String, val expiresAtMs: Long)

    private val file = File(context.filesDir, "xbox/account.bin")

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    @Synchronized
    fun load(): Tokens? = runCatching {
        if (!file.isFile) return null
        val data = file.readBytes()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, IV_BYTES)))
        val json = JSONObject(String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES), Charsets.UTF_8))
        Tokens(json.getString("a"), json.getString("r"), json.getLong("e"))
    }.getOrNull()

    @Synchronized
    fun save(tokens: Tokens) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val plain = JSONObject().put("a", tokens.accessToken).put("r", tokens.refreshToken)
            .put("e", tokens.expiresAtMs).toString().toByteArray(Charsets.UTF_8)
        val sealed = cipher.iv + cipher.doFinal(plain)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(sealed)
        if (!tmp.renameTo(file)) {
            file.writeBytes(sealed)
            tmp.delete()
        }
    }

    /** Signs out: the tokens are gone from the device (the key stays for the next sign-in). */
    @Synchronized
    fun clear() {
        file.delete()
    }

    private companion object {
        const val ALIAS = "kiwi360.xbox.account"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
