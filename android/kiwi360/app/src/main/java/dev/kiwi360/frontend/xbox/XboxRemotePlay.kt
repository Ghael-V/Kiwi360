// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox

import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

/**
 * Xbox streaming sessions over Microsoft's streaming service (gssv), for the offering of [grant]:
 * Remote Play to the user's own console ("xhome", sessions under `/v5/sessions/home`) or Xbox Cloud
 * Gaming ("xgpuweb"/"xgpuwebf2p", sessions under `/v5/sessions/cloud`, phase F2), which adds the
 * catalog, the queue and the long play token.
 *
 * Remote Play:
 * console list, session start and its states up to Provisioned, the console's addresses, and the
 * end of the session (phase F0), and the WebRTC signalling over the same service: SDP offer and
 * answer, ICE candidates and the session keepalive (phase F1, docs/XBOX_CLOUD_REMOTE.md §4).
 */
class XboxRemotePlay(private val grant: XboxAuth.Grant) {
    private val sessionRoot = if (grant.isCloud) "/v5/sessions/cloud" else "/v5/sessions/home"

    /** A game of the cloud catalog. [entitled] is null when the service doesn't say. */
    data class CloudTitle(
        val titleId: String,
        val productId: String?,
        val name: String,
        val entitled: Boolean?,
        val freeToPlay: Boolean,
        val inputTypes: Set<String>,
    )

    data class Console(
        val serverId: String,
        val name: String,
        val model: String?,
        val powerState: String,
        val streamingEnabled: Boolean,
    ) {
        val canConnect: Boolean get() = streamingEnabled && powerState != "Off" && powerState != "Shutdown"
    }

    /** A started session: its path under the region's base URI. */
    data class Session(val path: String)

    /** The console's addresses, for the ICE candidates of the next phase. */
    data class ServerDetails(val ipV4: String?, val ipV4Port: Int, val ipV6: String?, val ipV6Port: Int)

    class SessionFailed(val state: String, message: String) : Exception(message)

    private fun deviceInfo(): String = JSONObject()
        .put(
            "appInfo",
            JSONObject().put(
                "env",
                JSONObject().put("clientAppId", "www.xbox.com").put("clientAppType", "browser")
                    .put("clientAppVersion", "26.1.0"),
            ),
        )
        .put(
            "dev",
            JSONObject()
                .put("hw", JSONObject().put("make", Build.MANUFACTURER.take(40)).put("model", Build.MODEL.take(40)))
                // The honest Android profile asks for 720p (1080p is a later, optional profile).
                .put("os", JSONObject().put("name", "android").put("ver", Build.VERSION.RELEASE))
                .put(
                    "displayInfo",
                    JSONObject()
                        .put("dimensions", JSONObject().put("widthInPixels", 1280).put("heightInPixels", 720))
                        .put("pixelDensity", JSONObject().put("dpiX", 1).put("dpiY", 1)),
                ),
        ).toString()

    private fun call(stage: String, path: String, method: String = "GET", body: JSONObject? = null): Pair<Int, String> =
        XboxHttp.request(
            stage, grant.baseUri + path, method, body?.toString(),
            headers = mapOf(
                "Authorization" to "Bearer ${grant.gsToken}",
                "x-gssv-client" to "XboxComBrowser",
                "X-MS-Device-Info" to deviceInfo(),
            ),
        )

    private fun checked(stage: String, path: String, method: String = "GET", body: JSONObject? = null): String {
        val (status, text) = call(stage, path, method, body)
        if (status !in 200..299) throw XboxHttpException(stage, status, null, text.takeIf { it.isNotBlank() })
        return text
    }

    suspend fun consoles(): List<Console> = withContext(Dispatchers.IO) {
        val results = JSONObject(checked("CONSOLES", "/v6/servers/home?mr=50")).getJSONArray("results")
        (0 until results.length()).mapNotNull { i ->
            val e = results.optJSONObject(i) ?: return@mapNotNull null
            val id = e.optString("serverId").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) } ?: return@mapNotNull null
            val model = when (e.optString("consoleType")) {
                "XboxSeriesX" -> "Xbox Series X"
                "XboxSeriesS" -> "Xbox Series S"
                "XboxOne" -> "Xbox One"
                "XboxOneS" -> "Xbox One S"
                "XboxOneX" -> "Xbox One X"
                else -> e.optString("consoleType").takeIf { it.isNotBlank() }
            }
            Console(
                id, e.optString("deviceName").trim().ifBlank { model ?: "Xbox" }, model,
                e.optString("powerState").ifBlank { "Unknown" }, e.optBoolean("isStreamingEnabled", true),
            )
        }.distinctBy { it.serverId }
    }

    /** Starts a session on [console] and waits until it is Provisioned. [onState] sees every state. */
    suspend fun start(console: Console, onState: (String) -> Unit): Session =
        startSession("", console.serverId, onState) { error("CONNECT: not a cloud session") }

    /**
     * Starts [title] in the cloud and waits until it is Provisioned, through the queue
     * (WaitingForResources) and the long play token the session may ask for ([transferToken]).
     */
    suspend fun startCloud(title: CloudTitle, onState: (String) -> Unit, transferToken: suspend () -> String): Session =
        startSession(title.titleId, "", onState, transferToken)

    private suspend fun startSession(
        titleId: String,
        serverId: String,
        onState: (String) -> Unit,
        transferToken: suspend () -> String,
    ): Session = withContext(Dispatchers.IO) {
        val offsetMinutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val play = JSONObject()
            .put("clientSessionId", if (grant.isCloud) java.util.UUID.randomUUID().toString() else "")
            .put("titleId", titleId).put("systemUpdateGroup", "")
            .put("serverId", serverId).put("fallbackRegionNames", JSONArray())
            .put(
                "settings",
                JSONObject()
                    .put("nanoVersion", "V3;WebrtcTransport.dll").put("enableOptionalDataCollection", false)
                    .put("enableTextToSpeech", false).put("highContrast", 0)
                    .put("locale", Locale.getDefault().toLanguageTag())
                    .put("useIceConnection", false).put("timezoneOffsetMinutes", offsetMinutes)
                    .put("sdkType", "web").put("osName", "android"),
            )
        // The service may allocate before the answer arrives: keep the path even if the caller cancels.
        val path = withContext(NonCancellable) {
            val answer = JSONObject(checked("PLAY", "$sessionRoot/play", "POST", play))
            val raw = "/" + answer.getString("sessionPath").trimStart('/')
            val full = if (raw.startsWith("/v5/")) raw else "/v5$raw"
            require(full.matches(Regex(Regex.escape(sessionRoot) + "/[A-Za-z0-9_-]{1,100}"))) { "PLAY: unexpected session path" }
            full
        }
        val session = Session(path)
        Log.i(TAG, if (grant.isCloud) "Cloud session started" else "Session started on a console")
        // The cloud queue can take a while; a console answers within seconds.
        val deadline = System.currentTimeMillis() + if (grant.isCloud) 15 * 60_000 else 90_000
        var last = ""
        var connectSent = false
        var lastEstimateMs = 0L
        while (System.currentTimeMillis() < deadline) {
            val state = JSONObject(checked("STATE", "$path/state"))
            val name = state.optString("state")
            if (name != last) {
                last = name
                Log.i(TAG, "Session state: $name")
                onState(name)
            }
            when (name) {
                "Provisioned" -> return@withContext session
                "ReadyToConnect" -> if (!connectSent) {
                    checked("CONNECT", "$path/connect", "POST", JSONObject().put("userToken", transferToken()))
                    connectSent = true
                    Log.i(TAG, "Connect sent")
                }
                "WaitingForResources" -> if (grant.isCloud && System.currentTimeMillis() - lastEstimateMs > 30_000) {
                    lastEstimateMs = System.currentTimeMillis()
                    runCatching { JSONObject(checked("WAITTIME", "/v1/waittime/$titleId")) }.getOrNull()?.let {
                        val seconds = it.optInt("estimatedTotalWaitTimeInSeconds", -1)
                        Log.i(TAG, "Queue: about $seconds s")
                        if (seconds >= 0) onState("$name:$seconds")
                    }
                }
                "Failed" -> {
                    val details = state.optJSONObject("errorDetails")
                    throw SessionFailed(
                        name,
                        listOfNotNull(details?.optString("code"), details?.optString("message"))
                            .filter { it.isNotBlank() }.joinToString(": ").ifBlank { "Failed" },
                    )
                }
            }
            delay(1000)
        }
        throw SessionFailed(last, "timeout in state $last")
    }

    /** The cloud games this account played last, newest first (`/v2/titles/mru`). */
    suspend fun recentTitleIds(): List<String> = withContext(Dispatchers.IO) {
        val results = JSONObject(checked("RECENT", "/v2/titles/mru?mr=25")).optJSONArray("results") ?: JSONArray()
        (0 until results.length()).mapNotNull { results.optJSONObject(it)?.optString("titleId")?.takeIf { id -> id.isNotBlank() } }
    }

    /** The cloud catalog this account can play (`/v2/titles`): Game Pass's, or the free-to-play games. */
    suspend fun titles(): List<CloudTitle> = withContext(Dispatchers.IO) {
        val body = checked("TITLES", "/v2/titles")
        val results = JSONObject(body).optJSONArray("results") ?: JSONArray()
        (0 until results.length()).mapNotNull { i ->
            val e = results.optJSONObject(i) ?: return@mapNotNull null
            val id = e.optString("titleId").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) } ?: return@mapNotNull null
            val d = e.optJSONObject("details")
            fun text(o: JSONObject?, key: String) = o?.optString(key)?.takeIf { it.isNotBlank() && it != "null" }
            val inputs = d?.optJSONArray("supportedInputTypes")
            CloudTitle(
                id, text(d, "productId") ?: text(e, "productId"),
                text(d, "productTitle") ?: text(d, "name") ?: id,
                d?.takeIf { it.has("hasEntitlement") }?.optBoolean("hasEntitlement"),
                d?.optBoolean("isFreeInStore", false) == true,
                (0 until (inputs?.length() ?: 0)).mapNotNull { inputs?.optString(it) }.toSet(),
            )
        }.distinctBy { it.titleId }
    }

    suspend fun serverDetails(session: Session): ServerDetails = withContext(Dispatchers.IO) {
        val d = JSONObject(checked("CONFIGURATION", "${session.path}/configuration")).optJSONObject("serverDetails")
            ?: JSONObject()
        // Absent fields come as JSON null, which optString turns into "null".
        fun text(name: String) = if (d.isNull(name)) "" else d.optString(name)
        ServerDetails(
            text("ipV4Address").ifBlank { text("ipAddress") }.takeIf { it.isNotBlank() },
            d.optInt("ipV4Port", d.optInt("port")),
            text("ipV6Address").takeIf { it.isNotBlank() },
            d.optInt("ipV6Port"),
        )
    }

    /** The console's answer to our SDP offer. [inputVersion] is the input protocol version it chose. */
    data class Answer(val sdp: String, val inputVersion: Int)

    /** One ICE candidate as gssv carries it (the "candidate:" line without "a="). */
    data class Candidate(val sdpMid: String, val sdpMLineIndex: Int, val sdp: String)

    /**
     * Posts our SDP offer with the channel versions we speak, then waits for the console's answer.
     * The versions are the ones the web client sends today.
     */
    suspend fun negotiate(session: Session, offer: String): Answer = withContext(Dispatchers.IO) {
        val configuration = JSONObject()
            .put(
                "chatConfiguration",
                JSONObject().put("bytesPerSample", 2).put("expectedClipDurationMs", 20)
                    .put("format", JSONObject().put("codec", "opus").put("container", "webm"))
                    .put("numChannels", 1).put("sampleFrequencyHz", 24000),
            )
        listOf("chat" to 1, "control" to 3, "input" to 8, "message" to 1).forEach { (channel, max) ->
            configuration.put(channel, JSONObject().put("minVersion", 1).put("maxVersion", max))
        }
        checked(
            "SDP_OFFER", "${session.path}/sdp", "POST",
            JSONObject().put("messageType", "offer").put("requestId", "1").put("sdp", offer)
                .put("configuration", configuration),
        )
        val answer = exchange(session, "${session.path}/sdp", "SDP_ANSWER") as? JSONObject
            ?: throw IllegalStateException("SDP_ANSWER: unexpected answer")
        val sdp = if (answer.isNull("sdp")) "" else answer.optString("sdp")
        if (sdp.isBlank()) {
            throw IllegalStateException("SDP_ANSWER: no SDP (${answer.optString("status").ifBlank { "no status" }})")
        }
        Answer(sdp, answer.optInt("input", 0))
    }

    /**
     * Posts our ICE candidates and returns the console's, with the IPv4 route of a Teredo address
     * added (the console often only advertises its Teredo IPv6, which few networks route).
     */
    suspend fun exchangeCandidates(session: Session, local: List<Candidate>): List<Candidate> =
        withContext(Dispatchers.IO) {
            require(local.isNotEmpty()) { "ICE_LOCAL: no local candidates" }
            val array = JSONArray()
            local.distinct().forEach {
                array.put(
                    JSONObject().put("messageType", "iceCandidate").put("candidate", it.sdp)
                        .put("sdpMid", it.sdpMid).put("sdpMLineIndex", it.sdpMLineIndex),
                )
            }
            array.put(
                JSONObject().put("messageType", "iceCandidate").put("candidate", "a=end-of-candidates")
                    .put("sdpMid", local.first().sdpMid).put("sdpMLineIndex", local.first().sdpMLineIndex),
            )
            checked(
                "ICE_LOCAL", "${session.path}/ice", "POST",
                JSONObject().put("messageType", "iceCandidate").put("candidate", array),
            )
            val remote = when (val value = exchange(session, "${session.path}/ice", "ICE_REMOTE")) {
                is JSONArray -> value
                is JSONObject -> value.optJSONArray("candidates")
                else -> null
            } ?: JSONArray()
            (0 until remote.length()).mapNotNull { i ->
                val e = remote.optJSONObject(i) ?: return@mapNotNull null
                val sdp = e.optString("candidate").trim().removePrefix("a=")
                if (!sdp.startsWith("candidate:")) return@mapNotNull null
                Candidate(e.optString("sdpMid", "0"), e.optInt("sdpMLineIndex", 0), sdp)
            }.flatMap { teredoRoutes(it) + it }.distinct()
                .also { if (it.isEmpty()) throw IllegalStateException("ICE_REMOTE: no candidates from the console") }
        }

    /** Tells the service the session is still in use; without it the console ends it. */
    suspend fun keepAlive(session: Session) = withContext(Dispatchers.IO) {
        checked("KEEPALIVE", "${session.path}/keepalive", "POST", JSONObject())
        Unit
    }

    /**
     * Polls an exchange endpoint (SDP or ICE) until the console has answered. The answer comes as
     * a JSON string in "exchangeResponse"; until then the body is empty (204) or null.
     */
    private suspend fun exchange(session: Session, path: String, stage: String): Any {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val (status, text) = call(stage, path)
            if (status !in 200..299) throw XboxHttpException(stage, status, null, text.takeIf { it.isNotBlank() })
            if (text.isNotBlank()) {
                val value = JSONObject(text).opt("exchangeResponse")
                val parsed = when (value) {
                    null, JSONObject.NULL -> null
                    is String -> value.trim().takeIf { it.isNotEmpty() }
                        ?.let { if (it.startsWith("[")) JSONArray(it) else JSONObject(it) }
                    else -> value
                }
                if (parsed != null) return parsed
            }
            delay(500)
        }
        throw IllegalStateException("$stage: the console did not answer")
    }

    /**
     * A Teredo address (2001:0000::/32) carries the console's public IPv4 and port, inverted. Adds
     * that route on the port the console uses for streaming (9002) and on the encoded one.
     */
    private fun teredoRoutes(candidate: Candidate): List<Candidate> {
        val address = candidate.sdp.split(Regex("\\s+")).getOrNull(4) ?: return emptyList()
        if (!address.startsWith("2001:", ignoreCase = true)) return emptyList()
        val bytes = runCatching { java.net.InetAddress.getByName(address).address }.getOrNull() ?: return emptyList()
        if (bytes.size != 16 || bytes[0] != 0x20.toByte() || bytes[1] != 0x01.toByte() ||
            bytes[2] != 0.toByte() || bytes[3] != 0.toByte()
        ) return emptyList()
        val ipv4 = (12..15).joinToString(".") { ((bytes[it].toInt() and 0xFF) xor 0xFF).toString() }
        val port = (((bytes[10].toInt() and 0xFF) shl 8) or (bytes[11].toInt() and 0xFF)) xor 0xFFFF
        return listOf(9002, port).filter { it > 0 }.distinct().mapIndexed { i, p ->
            Candidate(candidate.sdpMid, candidate.sdpMLineIndex, "candidate:teredo$i 1 UDP 1 $ipv4 $p typ host")
        }
    }

    /** Ends the session on the service (best effort). */
    suspend fun stop(session: Session) = withContext(Dispatchers.IO + NonCancellable) {
        runCatching { call("DELETE", session.path, "DELETE") }
        Log.i(TAG, "Session ended")
    }

    private companion object {
        const val TAG = "Kiwi360-Xbox"
    }
}
