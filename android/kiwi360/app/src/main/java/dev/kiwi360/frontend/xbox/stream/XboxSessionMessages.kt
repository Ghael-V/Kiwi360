// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-FileCopyrightText: Copyright (c) 2026 Ricardex742 (xCloudNative, MIT)
// SPDX-License-Identifier: MIT

package dev.kiwi360.frontend.xbox.stream

import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/** Reasons of `serverInitiatedDisconnect`. Only the idle warning leaves the session running. */
enum class XboxDisconnectReason(val wire: String, val terminal: Boolean = true) {
    NEW_SESSION("KickByNewSession"),
    CLOSED_GAME("KickForClosedGame"),
    IDLE("KickForBeingIdle"),
    SIGN_OUT("KickForSignOut"),
    SHUTDOWN("KickForServerShutdown"),
    STOP("KickForStopCommand"),
    APP_ERROR("KickForAppError"),
    NO_CLIENT("KickForNoClientConnection"),
    OUT_OF_TIME("KickForOutOfStreamingTime"),
    IDLE_WARNING("WarningForBeingIdle", false),
}

/** [reason] is null for a reason this client does not know; [wire] is then what the server sent. */
internal data class XboxServerDisconnect(
    val reason: XboxDisconnectReason?,
    val wire: String,
    val hresult: Int? = null,
) {
    val terminal: Boolean get() = reason?.terminal ?: true
}

internal class XboxSessionResult(
    val replies: List<XboxOutgoing> = emptyList(),
    val disconnect: XboxServerDisconnect? = null,
)

/**
 * Server messages on the `message` channel. Only the server-initiated disconnect transaction is
 * answered (`TransactionComplete`); other notifications are observed and left alone, since generic
 * replies would need matching feature handlers. Guarded by XboxStreamProtocol's lock.
 */
internal class XboxSessionMessages {
    fun receive(json: JSONObject): XboxSessionResult {
        val type = json.optString("type")
        val id = (json.opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl) }
        val target = (json.opt("target") as? String)?.takeIf { it.startsWith('/') && it.length <= 256 && it.none(Char::isISOControl) }
        if (type != "TransactionStart" || target != SERVER_DISCONNECT || id == null) return XboxSessionResult()
        val body = content(json)
        val wire = (body?.opt("reason") as? String)?.take(64)?.filterNot(Char::isISOControl).orEmpty()
        val reason = XboxDisconnectReason.entries.firstOrNull { it.wire == wire }
        val rawHr = body?.opt("hr")
        val hr = (rawHr as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?.takeIf { it in Int.MIN_VALUE.toLong()..0xffffffffL }?.toInt()
        // Acknowledge this known transaction only.
        val ack = XboxChannelHandshake.encode(
            XboxChannels.MESSAGE,
            JSONObject().put("type", "TransactionComplete").put("id", id).put("content", "").put("cv", correlationVector()),
        )
        return XboxSessionResult(listOf(ack), XboxServerDisconnect(reason, wire.ifBlank { "Unknown" }, hr))
    }

    private fun content(json: JSONObject): JSONObject? = runCatching {
        when (val raw = json.opt("content")) {
            is JSONObject -> raw
            is String -> if (raw.length <= 8192) JSONObject(raw) else null
            else -> null
        }
    }.getOrNull()

    companion object {
        const val SERVER_DISCONNECT = "/streaming/sessionLifetimeManagement/serverInitiatedDisconnect"

        private fun correlationVector(): String = UUID.randomUUID().let { id ->
            val bytes = ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
            Base64.getEncoder().withoutPadding().encodeToString(bytes) + ".0"
        }
    }
}
