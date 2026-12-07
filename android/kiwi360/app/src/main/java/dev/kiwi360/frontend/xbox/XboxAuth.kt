// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Signs in to Xbox Live for Remote Play, the way the open clients do it today (protocol as
 * implemented by Greenlight and xCloudNative, both MIT; this is Kiwi360's own code):
 *
 * 1. Microsoft's device code flow: the user signs in on Microsoft's own page and types a short
 *    code. The app never sees the password.
 * 2. Xbox Live user token from the Microsoft access token ("d=" RPS ticket).
 * 3. XSTS for the streaming service (gssv) and, for the profile, for Xbox Live.
 * 4. gssv login for the "xhome" offering: the Remote Play bearer and its region.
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

    /** What Remote Play needs: the gssv bearer, its base URI, and who is signed in. */
    data class HomeGrant(val gsToken: String, val baseUri: String, val expiresAtMs: Long, val gamertag: String?)

    class SignInRequired(message: String) : Exception(message)

    val isSignedIn: Boolean get() = store.load() != null

    fun signOut() = store.clear()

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
    suspend fun homeGrant(): HomeGrant = withContext(Dispatchers.IO) {
        val user = try {
            userToken(accessToken())
        } catch (e: XboxHttpException) {
            if (e.status != 401) throw e
            userToken(accessToken(forceRefresh = true))
        }
        val userToken = user.getString("Token")
        val streaming = xsts(userToken, "http://gssv.xboxlive.com/")
        val home = JSONObject(
            XboxHttp.checked(
                "GSSV_LOGIN", HOME_LOGIN_URL, "POST",
                JSONObject().put("token", streaming.getString("Token")).put("offeringId", "xhome").toString(),
                headers = mapOf("x-gssv-client" to "XboxComBrowser"),
            ),
        )
        val regions = home.getJSONObject("offeringSettings").getJSONArray("regions")
        val region = (0 until regions.length()).map { regions.getJSONObject(it) }.firstOrNull { it.optBoolean("isDefault") }
            ?: throw IllegalStateException("GSSV_LOGIN: no default region")
        val baseUri = region.getString("baseUri").trimEnd('/')
        val host = java.net.URI(baseUri).host.orEmpty()
        require(baseUri.startsWith("https://") && host.endsWith(".xboxlive.com")) { "GSSV_LOGIN: unexpected region" }
        val gamertag = runCatching { gamertag(userToken) }.getOrNull()
        Log.i(TAG, "Remote Play grant for region ${region.optString("name")}")
        HomeGrant(
            home.getString("gsToken"), baseUri,
            System.currentTimeMillis() + home.optLong("durationInSeconds", 3600) * 1000, gamertag,
        )
    }

    private fun gamertag(userToken: String): String? {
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

        // Microsoft's own Xbox app (see the class comment).
        const val CLIENT_ID = "1f907974-e22b-4810-a9de-d9647380c97e"
        private const val SCOPE = "xboxlive.signin openid profile offline_access"
        private const val DEVICE_CODE_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode"
        private const val TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
        private const val USER_AUTH_URL = "https://user.auth.xboxlive.com/user/authenticate"
        private const val XSTS_URL = "https://xsts.auth.xboxlive.com/xsts/authorize"
        private const val HOME_LOGIN_URL = "https://xhome.gssv-play-prod.xboxlive.com/v2/login/user"
        private const val PROFILE_URL = "https://profile.xboxlive.com/users/me/profile/settings?settings=Gamertag"
    }
}
