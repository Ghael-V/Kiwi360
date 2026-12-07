// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-FileCopyrightText: Copyright (c) 2026 Ricardex742 (xCloudNative, MIT)
// SPDX-License-Identifier: MIT

package dev.kiwi360.frontend.xbox.stream

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The data channels the peer connection must create, in this order, all ordered = true. */
object XboxChannels {
    data class Spec(val label: String, val protocol: String)

    const val CONTROL = "control"
    const val INPUT = "input"
    const val MESSAGE = "message"
    const val CHAT = "chat"

    val ALL: List<Spec> = listOf(
        Spec(CONTROL, "controlV1"),
        Spec(INPUT, "1.0"),
        Spec(MESSAGE, "messageV1"),
        Spec(CHAT, "chatV1"),
    )
}

/** One outgoing data-channel message. Compared by identity: the startup sync tracks its own messages. */
internal class XboxOutgoing(val label: String, val bytes: ByteArray, val binary: Boolean = false)

/**
 * Presentation characteristics sent as `/streaming/characteristics/dimensionschanged`: the physical
 * size of the drawn video in millimetres and the view's size in pixels.
 */
data class XboxDisplayDimensions(
    val horizontalMm: Int,
    val verticalMm: Int,
    val preferredWidth: Int,
    val preferredHeight: Int,
) {
    init {
        require(horizontalMm > 0 && verticalMm > 0 && preferredWidth > 0 && preferredHeight > 0)
    }

    internal fun content(): JSONObject = JSONObject()
        .put("horizontal", horizontalMm).put("vertical", verticalMm)
        .put("preferredWidth", preferredWidth).put("preferredHeight", preferredHeight)
        .put("safeAreaLeft", 0).put("safeAreaTop", 0)
        .put("safeAreaRight", preferredWidth).put("safeAreaBottom", preferredHeight)
        .put("supportsCustomResolution", true)

    companion object {
        /** [width]×[height]: the view; [videoWidth]×[videoHeight]: the video as drawn in it. */
        fun fromPixels(
            width: Int,
            height: Int,
            videoWidth: Int,
            videoHeight: Int,
            dpiX: Float,
            dpiY: Float,
            fallbackDpi: Float = 160f,
        ): XboxDisplayDimensions {
            require(width > 0 && height > 0 && videoWidth > 0 && videoHeight > 0)
            val fallback = fallbackDpi.takeIf { it.isFinite() && it > 0 } ?: 160f
            fun millimetres(pixels: Int, dpi: Float) =
                (pixels * 25.4 / (dpi.takeIf { it.isFinite() && it > 0 } ?: fallback)).toInt().coerceAtLeast(1)
            return XboxDisplayDimensions(
                millimetres(videoWidth, dpiX), millimetres(videoHeight, dpiY), width, height,
            )
        }
    }
}

/**
 * Gamepad slot 0's reset/registration cycle at startup: `gamepadChanged(0, wasAdded=false)` with
 * the authorization, then `gamepadChanged(0, wasAdded=true)` [DELAY_MS] after the removal went out.
 * Never synthesizes a button. Guarded by XboxStreamProtocol's lock.
 */
internal class XboxGamepadStartupSync(private val clockMs: () -> Long) {
    enum class Sent { NONE, REMOVAL, ADDITION }

    private var phase = "NOT_STARTED"
    private var startedAt = 0L
    private var removal: XboxOutgoing? = null
    private var addition: XboxOutgoing? = null
    private var removed = false
    private var closed = false
    var registered = false
        private set

    fun begin(): XboxOutgoing {
        check(phase == "NOT_STARTED" && !closed)
        startedAt = clockMs()
        phase = "WAITING"
        return change(false).also { removal = it }
    }

    /** Time left before the registration is due, or null if it is not waiting for it. */
    fun remainingMs(): Long? = if (!closed && phase == "WAITING" && removed) {
        (DELAY_MS - (clockMs() - startedAt).coerceAtLeast(0)).coerceAtLeast(0)
    } else {
        null
    }

    fun due(): List<XboxOutgoing> {
        if (remainingMs() != 0L) return emptyList()
        phase = "QUEUED"
        return listOf(change(true).also { addition = it })
    }

    fun sent(message: XboxOutgoing): Sent {
        if (closed) return Sent.NONE
        if (message === removal && !removed) {
            removed = true
            return Sent.REMOVAL
        }
        if (message === addition && !registered) {
            registered = true
            phase = "ADDED"
            return Sent.ADDITION
        }
        return Sent.NONE
    }

    fun close() {
        closed = true
        if (!registered) phase = "CANCELLED"
    }

    private fun change(added: Boolean) = XboxChannelHandshake.gamepadChanged(0, added)

    companion object {
        const val DELAY_MS = 500L
    }
}

/**
 * Ordered protocol transitions of the Remote Play session; the open callbacks of the three channels
 * can arrive in any order. Guarded by XboxStreamProtocol's lock.
 *
 * 1. `message` opens: send `Handshake`.
 * 2. `HandshakeAck` received and `message`, `control` and `input` open: authorization, slot 0 reset,
 *    ClientMetadata, client configuration, dimensions and the resolution request, in that order.
 */
internal class XboxChannelHandshake(
    private val resolutionAlias: String,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    val sessionMessages = XboxSessionMessages()
    val gamepadSync = XboxGamepadStartupSync(clockMs)
    private val opened = mutableSetOf<String>()
    private var acknowledged = false
    var displayDimensions: XboxDisplayDimensions? = null
    var ready = false
        private set

    fun isOpen(label: String) = label in opened

    fun onOpen(label: String): List<XboxOutgoing> {
        if (!opened.add(label)) return emptyList()
        val messages = mutableListOf<XboxOutgoing>()
        if (label == XboxChannels.MESSAGE) {
            messages += encode(
                XboxChannels.MESSAGE,
                JSONObject().put("type", "Handshake").put("version", "messageV1")
                    .put("id", UUID.randomUUID().toString()).put("cv", "0"),
            )
        }
        messages += startIfReady()
        return messages
    }

    fun onHandshakeAck(): List<XboxOutgoing> {
        acknowledged = true
        return startIfReady()
    }

    fun onGamepadSyncDue(): List<XboxOutgoing> = gamepadSync.due()

    private fun startIfReady(): List<XboxOutgoing> {
        if (ready || !acknowledged ||
            !opened.containsAll(listOf(XboxChannels.MESSAGE, XboxChannels.CONTROL, XboxChannels.INPUT))
        ) {
            return emptyList()
        }
        ready = true
        // Remote Play: no cloud title activation, so no system UIs (the game-time UI is xCloud's).
        return listOf(
            encode(
                XboxChannels.CONTROL,
                JSONObject().put("message", "authorizationRequest").put("accessKey", ACCESS_KEY),
            ),
            // Reset the logical slot before the delayed registration, independently of user input.
            gamepadSync.begin(),
            // The server must learn maxTouchPoints before touchInputEnabled, as in the web client.
            XboxOutgoing(XboxChannels.INPUT, XboxGamepadPacket.metadata(0.0, 0), true),
            config(
                "/streaming/systemUi/configuration",
                JSONObject().put("version", JSONArray(listOf(0, 2, 0))).put("systemUis", JSONArray()),
            ),
            config(
                "/streaming/properties/clientappinstallidchanged",
                JSONObject().put("clientAppInstallId", UUID.randomUUID().toString()),
            ),
            config("/streaming/characteristics/orientationchanged", JSONObject().put("orientation", 0)),
            config("/streaming/characteristics/touchinputenabledchanged", JSONObject().put("touchInputEnabled", false)),
            config("/streaming/characteristics/clientdevicecapabilities", JSONObject()),
        ) + listOfNotNull(displayDimensions?.let(::dimensions)) + resolutionRequest(resolutionAlias)
    }

    companion object {
        /** Constant of the Xbox web client. */
        private const val ACCESS_KEY = "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E"

        private fun config(target: String, content: JSONObject) = encode(
            XboxChannels.MESSAGE,
            JSONObject().put("type", "Message").put("target", target)
                .put("id", UUID.randomUUID().toString()).put("cv", "").put("content", content.toString()),
        )

        /** Xbox web SDK: ControlChannel.sendUserRequestedResolutionUpdate, after connecting input. */
        fun resolutionRequest(alias: String) = encode(
            XboxChannels.CONTROL,
            JSONObject().put("message", "userRequestedResolutionUpdate").put("resolutionAlias", alias),
        )

        fun dimensions(display: XboxDisplayDimensions) = config(
            "/streaming/characteristics/dimensionschanged", display.content(),
        )

        fun gamepadChanged(index: Int, added: Boolean) = encode(
            XboxChannels.CONTROL,
            JSONObject().put("message", "gamepadChanged").put("gamepadIndex", index).put("wasAdded", added),
        )

        fun keyframeRequest() = encode(
            XboxChannels.CONTROL,
            JSONObject().put("message", "videoKeyframeRequested").put("ifrRequested", true),
        )

        fun encode(label: String, json: JSONObject) = XboxOutgoing(label, json.toString().toByteArray(Charsets.UTF_8))
    }
}
