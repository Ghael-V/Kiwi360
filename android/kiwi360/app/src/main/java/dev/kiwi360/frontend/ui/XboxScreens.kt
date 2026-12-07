// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiwi360.frontend.xbox.XboxAuth
import dev.kiwi360.frontend.xbox.XboxRemotePlay
import jp.xenia.emulator.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private sealed interface XboxStage {
    data object Notice : XboxStage
    data object SignedOut : XboxStage
    class Code(val code: XboxAuth.DeviceCode) : XboxStage
    data object Loading : XboxStage
    class Ready(val grant: XboxAuth.HomeGrant, val consoles: List<XboxRemotePlay.Console>) : XboxStage
    class Error(val text: String) : XboxStage
}

/**
 * Xbox (beta), phase F0: sign in on Microsoft's page, list the user's consoles and start a Remote
 * Play session up to the point where the console is ready (no video yet).
 */
@Composable
internal fun XboxScreen(state: AppState) {
    val context = LocalContext.current
    val auth = remember { XboxAuth(context) }
    val prefs = remember { context.getSharedPreferences("kiwi_xbox", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val requester = remember { FocusRequester() }
    var refresh by remember { mutableIntStateOf(0) }
    var stage by remember {
        mutableStateOf<XboxStage>(
            when {
                !prefs.getBoolean("notice_accepted", false) -> XboxStage.Notice
                auth.isSignedIn -> XboxStage.Loading
                else -> XboxStage.SignedOut
            },
        )
    }
    val log = remember { mutableStateListOf<String>() }
    var sessionJob by remember { mutableStateOf<Job?>(null) }
    var session by remember { mutableStateOf<Pair<XboxRemotePlay, XboxRemotePlay.Session>?>(null) }

    fun failText(e: Throwable): String = when (e) {
        is XboxAuth.SignInRequired -> context.getString(R.string.xbox_sign_in_again)
        else -> context.getString(R.string.xbox_error, e.message ?: e.javaClass.simpleName)
    }

    // Loading: the Remote Play grant and the consoles, from the stored sign-in.
    LaunchedEffect(stage is XboxStage.Loading, refresh) {
        if (stage !is XboxStage.Loading) return@LaunchedEffect
        stage = try {
            val grant = auth.homeGrant()
            XboxStage.Ready(grant, XboxRemotePlay(grant).consoles())
        } catch (e: Exception) {
            if (e is XboxAuth.SignInRequired) XboxStage.SignedOut else XboxStage.Error(failText(e))
        }
    }
    // Code shown: wait for the user to sign in on Microsoft's page.
    val code = (stage as? XboxStage.Code)?.code
    LaunchedEffect(code) {
        if (code == null) return@LaunchedEffect
        stage = try {
            auth.awaitSignIn(code)
            XboxStage.Loading
        } catch (e: Exception) {
            XboxStage.Error(failText(e))
        }
    }

    val back = {
        sessionJob?.cancel()
        session?.let { (client, s) -> scope.launch { client.stop(s) } }
        state.screen = Screen.Dashboard
    }
    SubScreen(stringResource(R.string.xbox_title), listOf("A" to stringResource(R.string.hint_select)), back) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = LIST) {
            when (val current = stage) {
                XboxStage.Notice -> {
                    item { Paragraph(stringResource(R.string.xbox_notice)) }
                    item {
                        XboxTile(stringResource(R.string.xbox_notice_accept), Kiwi.Green, requester) {
                            prefs.edit().putBoolean("notice_accepted", true).apply()
                            stage = if (auth.isSignedIn) XboxStage.Loading else XboxStage.SignedOut
                        }
                    }
                    item { XboxTile(stringResource(R.string.import_cancel), Kiwi.Slate) { back() } }
                }
                XboxStage.SignedOut -> {
                    item { Paragraph(stringResource(R.string.xbox_sign_in_desc)) }
                    item {
                        XboxTile(stringResource(R.string.xbox_sign_in), Kiwi.Green, requester) {
                            scope.launch {
                                stage = try {
                                    XboxStage.Code(auth.requestDeviceCode())
                                } catch (e: Exception) {
                                    XboxStage.Error(failText(e))
                                }
                            }
                        }
                    }
                }
                is XboxStage.Code -> {
                    item { Paragraph(stringResource(R.string.xbox_code_desc, current.code.verificationUri)) }
                    item {
                        Text(
                            current.code.userCode, color = Kiwi.Ink, fontSize = 44.sp, fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )
                    }
                    item {
                        XboxTile(stringResource(R.string.xbox_open_page), Kiwi.Green, requester) {
                            copyCode(context, current.code.userCode)
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(current.code.verificationUri))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        }
                    }
                    item {
                        XboxTile(stringResource(R.string.xbox_copy_code), Kiwi.Slate) {
                            copyCode(context, current.code.userCode)
                        }
                    }
                    item { Paragraph(stringResource(R.string.xbox_waiting)) }
                }
                XboxStage.Loading -> item { Paragraph(stringResource(R.string.xbox_loading)) }
                is XboxStage.Error -> {
                    item { Paragraph(current.text) }
                    item {
                        XboxTile(stringResource(R.string.xbox_retry), Kiwi.Green, requester) {
                            stage = if (auth.isSignedIn) XboxStage.Loading else XboxStage.SignedOut
                            refresh++
                        }
                    }
                }
                is XboxStage.Ready -> {
                    item {
                        Paragraph(
                            current.grant.gamertag?.let { stringResource(R.string.xbox_signed_in_as, it) }
                                ?: stringResource(R.string.xbox_signed_in),
                        )
                    }
                    if (current.consoles.isEmpty()) {
                        item { Paragraph(stringResource(R.string.xbox_no_consoles)) }
                    }
                    items(current.consoles, key = { it.serverId }) { console ->
                        val first = console == current.consoles.first()
                        ConsoleTile(console, if (first) requester else null) {
                            if (sessionJob?.isActive == true) return@ConsoleTile
                            log.clear()
                            sessionJob = scope.launch {
                                val client = XboxRemotePlay(current.grant)
                                try {
                                    log += context.getString(R.string.xbox_starting, console.name)
                                    val s = client.start(console) { log += it }
                                    session = client to s
                                    val d = client.serverDetails(s)
                                    log += context.getString(R.string.xbox_ready)
                                    log += "IPv4 ${d.ipV4 ?: "-"}:${d.ipV4Port} · IPv6 ${d.ipV6 ?: "-"}:${d.ipV6Port}"
                                } catch (e: Exception) {
                                    log += failText(e)
                                }
                            }
                        }
                    }
                    items(log.toList()) { line -> Paragraph(line) }
                    if (session != null) {
                        item {
                            XboxTile(stringResource(R.string.xbox_end_session), Kiwi.Slate) {
                                val (client, s) = session ?: return@XboxTile
                                session = null
                                scope.launch {
                                    client.stop(s)
                                    log += context.getString(R.string.xbox_session_ended)
                                }
                            }
                        }
                    }
                    item {
                        XboxTile(stringResource(R.string.xbox_refresh), Kiwi.Slate) {
                            stage = XboxStage.Loading
                            refresh++
                        }
                    }
                    item {
                        XboxTile(stringResource(R.string.xbox_sign_out), Kiwi.Slate) {
                            auth.signOut()
                            stage = XboxStage.SignedOut
                        }
                    }
                }
            }
        }
    }
    InitialFocus(requester, stage)
}

private fun copyCode(context: Context, code: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("code", code))
    Toast.makeText(context, context.getString(R.string.xbox_code_copied), Toast.LENGTH_SHORT).show()
}

@Composable
private fun Paragraph(text: String) {
    Text(text, color = Kiwi.Ink, fontSize = 16.sp)
}

@Composable
private fun XboxTile(text: String, color: Color, focusRequester: FocusRequester? = null, onClick: () -> Unit) {
    MetroTile(620.dp, 52.dp, color, onClick, focusRequester = focusRequester) {
        Text(
            text, color = Color.White, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 14.dp),
        )
    }
}

@Composable
private fun ConsoleTile(console: XboxRemotePlay.Console, focusRequester: FocusRequester?, onClick: () -> Unit) {
    val power = when (console.powerState) {
        "On" -> stringResource(R.string.xbox_power_on)
        "ConnectedStandby" -> stringResource(R.string.xbox_power_standby)
        "Off", "Shutdown" -> stringResource(R.string.xbox_power_off)
        else -> console.powerState
    }
    MetroTile(
        620.dp, 72.dp, if (console.canConnect) Kiwi.GreenDeep else Kiwi.Slate, onClick,
        focusRequester = focusRequester,
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.Center) {
            Text(console.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(console.model, power, stringResource(R.string.xbox_remote_off).takeIf { !console.streamingEnabled })
                    .joinToString(" · "),
                color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp,
            )
        }
    }
}
