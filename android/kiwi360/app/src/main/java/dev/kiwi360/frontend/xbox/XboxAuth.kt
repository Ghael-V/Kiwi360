// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Signs in to Xbox Live for Remote Play, the way the open clients do it today (protocol as
 * implemented by Greenlight and xCloudNative, both MIT; this is Kiwi360's own code):
 *
 * 1. Microsoft's device code flow: the user signs in on Microsoft's own page and types a short
 *    code. The app never sees the password.
 * 2. Xbox Live user token from the Microsoft access token ("d=" RPS ticket).
 * 3. XSTS for the streaming service (gssv) and, for the profile, for Xbox Live.
 * 4. gssv login for an offering: "xhome" (Remote Play) or, for Xbox Cloud Gaming, "xgpuweb"
 *    (Game Pass), else "xgpuwebf2p" (free-to-play games only, no subscription): its bearer and region.
 * 5. For a cloud session that asks for it (ReadyToConnect), the long play token (LPT) from Microsoft's
 *    login, made from the same sign-in.
 *
 * The tokens of steps 2 to 4 are kept until shortly before they expire (in memory and, sealed, in
 * [XboxTokenStore]): each step costs about a second, and opening the Xbox section walked all of them.
 *
 * Uses the client id of Microsoft's own Xbox app, as every open client does: Microsoft may change
 * or block it (docs/XBOX_CLOUD_REMOTE.md, §3.3).
 */
class XboxAuth(context: Context) {
    private val store = XboxTokenStore(context)

    data class DeviceCode(
        val userCode: String,
        val deviceCode: String,
        val verificationUri: String,
        val intervalMs: Long,
        val expiresAtMs: Long,
    )

    /** A gssv bearer for one [offering], and the base URI of the user's region for it. */
    data class Grant(
        val offering: String,
        val gsToken: String,
        val baseUri: String,
        val expiresAtMs: Long,
    ) {
        val isCloud: Boolean get() = offering != OFFERING_HOME
    }

    class SignInRequired(message: String) : Exception(message)

    val isSignedIn: Boolean get() = store.load() != null

    fun signOut() {
        store.clear()
        session = null
    }

    /** Drops the kept Xbox tokens (not the sign-in): the next call makes them again. */
    private fun forgetXboxTokens() {
        store.clearSession()
        session = JSONObject()
    }

    /**
     * Runs [block] with a grant for Remote Play or, if [cloud], for Xbox Cloud Gaming. A kept grant
     * the service refuses (401: revoked before its time) is dropped and [block] runs once more with
     * a new one.
     */
    suspend fun <T> withGrant(cloud: Boolean, block: suspend (Grant) -> T): T {
        val grant = if (cloud) cloudGrant() else homeGrant()
        return try {
            block(grant)
        } catch (e: XboxHttpException) {
            if (e.status != 401) throw e
            Log.i(TAG, "Kept tokens refused (${e.stage}), making new ones")
            lock.withLock { forgetXboxTokens() }
            block(if (cloud) cloudGrant() else homeGrant())
        }
    }

    suspend fun requestDeviceCode(): DeviceCode = withContext(Dispatchers.IO) {
        val data = JSONObject(
            XboxHttp.checked(
                "DEVICE_CODE", DEVICE_CODE_URL, "POST",
                XboxHttp.form("client_id" to CLIENT_ID, "scope" to SCOPE),
                "application/x-www-form-urlencoded",
            ),
        )
        val uri = data.getString("verification_uri")
        // Only ever send the user to Microsoft's own sign-in pages.
        val host = runCatching { java.net.URI(uri) }.getOrNull()?.takeIf { it.scheme == "https" }?.host.orEmpty()
        require(host == "microsoft.com" || host.endsWith(".microsoft.com") || host == "login.live.com" ||
            host == "login.microsoftonline.com") { "DEVICE_CODE: unexpected sign-in address" }
        DeviceCode(
            data.getString("user_code"), data.getString("device_code"), uri,
            data.optLong("interval", 5).coerceAtLeast(1) * 1000,
            System.currentTimeMillis() + data.getLong("expires_in") * 1000,
        )
    }

    /** Waits until the user has signed in on Microsoft's page, then keeps the tokens. */
    suspend fun awaitSignIn(code: DeviceCode) = withContext(Dispatchers.IO) {
        var interval = code.intervalMs
        while (System.currentTimeMillis() < code.expiresAtMs) {
            delay(interval)
            try {
                val data = JSONObject(
                    XboxHttp.checked(
                        "TOKEN", TOKEN_URL, "POST",
                        XboxHttp.form(
                            "client_id" to CLIENT_ID,
                            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                            "device_code" to code.deviceCode,
                        ),
                        "application/x-www-form-urlencoded",
                    ),
                )
                save(data, previousRefresh = null)
                Log.i(TAG, "Signed in")
                return@withContext
            } catch (e: XboxHttpException) {
                when (e.code) {
                    "authorization_pending" -> Unit
                    "slow_down" -> interval += 5000
                    "expired_token" -> throw SignInRequired("expired")
                    "authorization_declined", "access_denied" -> throw SignInRequired("declined")
                    else -> throw e
                }
            }
        }
        throw SignInRequired("expired")
    }

    private fun save(data: JSONObject, previousRefresh: String?) {
        val refresh = data.optString("refresh_token").takeIf { it.isNotBlank() } ?: previousRefresh
            ?: throw SignInRequired("no refresh token")
        store.save(
            XboxTokenStore.Tokens(
                data.getString("access_token"), refresh,
                System.currentTimeMillis() + data.optLong("expires_in", 3600) * 1000,
            ),
        )
    }

    /** A Microsoft access token that is still valid, refreshing it (and the refresh token) if needed. */
    private fun accessToken(forceRefresh: Boolean = false): String {
        val tokens = store.load() ?: throw SignInRequired("signed out")
        if (!forceRefresh && tokens.expiresAtMs - System.currentTimeMillis() > 60_000) return tokens.accessToken
        val data = try {
            JSONObject(
                XboxHttp.checked(
                    "REFRESH", TOKEN_URL, "POST",
                    XboxHttp.form(
                        "client_id" to CLIENT_ID, "grant_type" to "refresh_token",
                        "refresh_token" to tokens.refreshToken, "scope" to SCOPE,
                    ),
                    "application/x-www-form-urlencoded",
                ),
            )
        } catch (e: XboxHttpException) {
            if (e.code == "invalid_grant") {
                store.clear()
                throw SignInRequired("session ended")
            }
            throw e
        }
        save(data, tokens.refreshToken)
        return data.getString("access_token")
    }

    private fun userToken(accessToken: String): JSONObject = JSONObject(
        XboxHttp.checked(
            "XBL_USER", USER_AUTH_URL, "POST",
            JSONObject()
                .put("RelyingParty", "http://auth.xboxlive.com").put("TokenType", "JWT")
                .put(
                    "Properties",
                    JSONObject().put("AuthMethod", "RPS").put("SiteName", "user.auth.xboxlive.com")
                        .put("RpsTicket", "d=$accessToken"),
                ).toString(),
            headers = mapOf("x-xbl-contract-version" to "1"),
        ),
    )

    private fun xsts(userToken: String, relyingParty: String): JSONObject = JSONObject(
        XboxHttp.checked(
            "XSTS", XSTS_URL, "POST",
            JSONObject()
                .put("RelyingParty", relyingParty).put("TokenType", "JWT")
                .put("Properties", JSONObject().put("SandboxId", "RETAIL").put("UserTokens", JSONArray().put(userToken)))
                .toString(),
            headers = mapOf("x-xbl-contract-version" to "1"),
        ),
    )

    private fun userHash(token: JSONObject): String =
        token.getJSONObject("DisplayClaims").getJSONArray("xui").getJSONObject(0).getString("uhs")

    /** The Remote Play bearer for the user's region, made from the stored sign-in. */
    suspend fun homeGrant(): Grant = grant(listOf(OFFERING_HOME))

    /**
     * The Xbox Cloud Gaming bearer: Game Pass's offering, else the free-to-play one, which every
     * account gets (its catalog is the free-to-play games).
     */
    suspend fun cloudGrant(): Grant = grant(listOf(OFFERING_CLOUD, OFFERING_CLOUD_F2P))

    private suspend fun grant(offerings: List<String>): Grant = withContext(Dispatchers.IO) {
        // One at a time: Remote Play and the cloud ask together, and the second takes what the first made.
        val streaming = lock.withLock {
            for (offering in offerings) {
                kept("grant:$offering")?.let {
                    return@withContext it.toGrant(offering, session().getJSONObject("grant:$offering").optLong("x"))
                }
            }
            kept("xsts") ?: xsts(user().getString("Token"), GSSV_RELYING_PARTY).also { keep("xsts", it, notAfter(it)) }
        }
        var failure: Exception? = null
        for (offering in offerings) {
            val login = try {
                JSONObject(
                    XboxHttp.checked(
                        "GSSV_LOGIN", "https://$offering.gssv-play-prod.xboxlive.com/v2/login/user", "POST",
                        JSONObject().put("token", streaming.getString("Token")).put("offeringId", offering).toString(),
                        headers = mapOf("x-gssv-client" to "XboxComBrowser"),
                    ),
                )
            } catch (e: XboxHttpException) {
                // Without Game Pass the cloud offering refuses the login; the next one may not.
                Log.i(TAG, "Offering $offering refused (${e.status})")
                failure = e
                continue
            }
            val regions = login.getJSONObject("offeringSettings").getJSONArray("regions")
            val region = (0 until regions.length()).map { regions.getJSONObject(it) }.firstOrNull { it.optBoolean("isDefault") }
                ?: throw IllegalStateException("GSSV_LOGIN: no default region")
            val baseUri = region.getString("baseUri").trimEnd('/')
            val host = java.net.URI(baseUri).host.orEmpty()
            require(baseUri.startsWith("https://") && host.endsWith(".xboxlive.com")) { "GSSV_LOGIN: unexpected region" }
            Log.i(TAG, "Grant for $offering, region ${region.optString("name")}")
            val grant = Grant(
                offering, login.getString("gsToken"), baseUri,
                System.currentTimeMillis() + login.optLong("durationInSeconds", 3600) * 1000,
            )
            lock.withLock {
                keep("grant:$offering", JSONObject().put("gsToken", grant.gsToken).put("baseUri", grant.baseUri), grant.expiresAtMs)
            }
            return@withContext grant
        }
        throw failure ?: IllegalStateException("GSSV_LOGIN: no offering")
    }

    /** The signed-in gamertag, asked once and kept with the Xbox tokens; null if the profile won't say. */
    suspend fun gamertag(): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            session().optString("gamertag").takeIf { it.isNotBlank() }
                ?: runCatching { profileGamertag(user().getString("Token")) }.getOrNull()?.also {
                    session().put("gamertag", it)
                    store.saveSession(session())
                }
        }
    }

    /** The Xbox Live user token, kept or made from the Microsoft access token. Under [lock]. */
    private fun user(): JSONObject = kept("user") ?: run {
        try {
            userToken(accessToken())
        } catch (e: XboxHttpException) {
            if (e.status != 401) throw e
            userToken(accessToken(forceRefresh = true))
        }
    }.also { keep("user", it, notAfter(it)) }

    private fun session(): JSONObject = session ?: (store.loadSession() ?: JSONObject()).also { session = it }

    /** The kept value of [key] if it has some time left. Under [lock]. */
    private fun kept(key: String): JSONObject? {
        val entry = session().optJSONObject(key) ?: return null
        return entry.optJSONObject("v")?.takeIf { entry.optLong("x") - System.currentTimeMillis() > KEEP_MARGIN_MS }
    }

    /** Keeps [value] until [expiresAtMs]. Under [lock]. */
    private fun keep(key: String, value: JSONObject, expiresAtMs: Long) {
        session().put(key, JSONObject().put("v", value).put("x", expiresAtMs))
        store.saveSession(session())
    }

    private fun notAfter(token: JSONObject): Long =
        runCatching { Instant.parse(token.getString("NotAfter")).toEpochMilli() }.getOrDefault(0L)

    private fun JSONObject.toGrant(offering: String, expiresAtMs: Long) =
        Grant(offering, getString("gsToken"), getString("baseUri"), expiresAtMs)

    /**
     * The long play token a cloud session asks for when it is ReadyToConnect: Microsoft's login
     * mints it from the stored refresh token. The refresh token it may return is not kept: the one
     * from the sign-in stays the one the app refreshes with.
     */
    suspend fun transferToken(): String = withContext(Dispatchers.IO) {
        val tokens = store.load() ?: throw SignInRequired("signed out")
        val data = try {
            JSONObject(
                XboxHttp.checked(
                    "LPT", TRANSFER_TOKEN_URL, "POST",
                    XboxHttp.form(
                        "client_id" to CLIENT_ID, "grant_type" to "refresh_token",
                        "refresh_token" to tokens.refreshToken, "scope" to TRANSFER_SCOPE,
                    ),
                    "application/x-www-form-urlencoded",
                ),
            )
        } catch (e: XboxHttpException) {
            if (e.code == "invalid_grant") throw SignInRequired("session ended")
            throw e
        }
        data.getString("access_token").takeIf { it.isNotBlank() } ?: throw IllegalStateException("LPT: empty token")
    }

    private fun profileGamertag(userToken: String): String? {
        val web = xsts(userToken, "http://xboxlive.com")
        val body = XboxHttp.checked(
            "PROFILE", PROFILE_URL,
            headers = mapOf(
                "Authorization" to "XBL3.0 x=${userHash(web)};${web.getString("Token")}",
                "x-xbl-contract-version" to "2",
            ),
        )
        val settings = JSONObject(body).getJSONArray("profileUsers").getJSONObject(0).getJSONArray("settings")
        return (0 until settings.length()).map { settings.getJSONObject(it) }
            .firstOrNull { it.optString("id") == "Gamertag" }?.optString("value")
    }

    companion object {
        private const val TAG = "Kiwi360-Xbox"

        // Shared by every XboxAuth of the process: the section, the account screen and the stream.
        private val lock = Mutex()
        private var session: JSONObject? = null
        // Kept tokens are given up this long before they expire, so none dies in the middle of a call.
        private const val KEEP_MARGIN_MS = 5 * 60_000L
        private const val GSSV_RELYING_PARTY = "http://gssv.xboxlive.com/"

        // Microsoft's own Xbox app (see the class comment).
        const val CLIENT_ID = "1f907974-e22b-4810-a9de-d9647380c97e"
        private const val SCOPE = "xboxlive.signin openid profile offline_access"
        private const val DEVICE_CODE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode"
        private const val TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
        private const val USER_AUTH_URL = "https://user.auth.xboxlive.com/user/authenticate"
        private const val XSTS_URL = "https://xsts.auth.xboxlive.com/xsts/authorize"
        private const val TRANSFER_TOKEN_URL = "https://login.live.com/oauth20_token.srf"
        private const val TRANSFER_SCOPE = "service::http://Passport.NET/purpose::PURPOSE_XBOX_CLOUD_CONSOLE_TRANSFER_TOKEN"
        const val OFFERING_HOME = "xhome"
        const val OFFERING_CLOUD = "xgpuweb"
        const val OFFERING_CLOUD_F2P = "xgpuwebf2p"
        private const val PROFILE_URL = "https://profile.xboxlive.com/users/me/profile/settings?settings=Gamertag"
    }
}
