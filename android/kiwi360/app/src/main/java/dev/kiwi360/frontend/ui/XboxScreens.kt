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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiwi360.frontend.xbox.XboxAuth
import dev.kiwi360.frontend.xbox.XboxRemotePlay
import dev.kiwi360.frontend.xbox.stream.XboxStreamActivity
import jp.xenia.emulator.R
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

private sealed interface XboxStage {
    data object Notice : XboxStage
    data object SignedOut : XboxStage
    class Code(val code: XboxAuth.DeviceCode) : XboxStage
    data object Loading : XboxStage
    class Ready(val grant: XboxAuth.HomeGrant, val consoles: List<XboxRemotePlay.Console>) : XboxStage
    class Error(val text: String) : XboxStage
}

/**
 * Xbox (beta): sign in on Microsoft's page and list the user's consoles; a console opens its
 * Remote Play stream (XboxStreamActivity). Reached from the dashboard's Xbox section and from Settings.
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

    val back = { state.screen = Screen.Dashboard }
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
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                            Text(
                                current.code.userCode, color = Kiwi.Ink, fontSize = 44.sp, fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(vertical = 6.dp),
                            )
                            // The same page on a phone: scanned, only the code is left to type there.
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                QrCode(current.code.verificationUri, Modifier.size(132.dp))
                                Text(
                                    stringResource(R.string.xbox_scan_qr), color = Kiwi.InkSoft, fontSize = 14.sp,
                                    modifier = Modifier.width(200.dp),
                                )
                            }
                        }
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
                            if (console.canConnect) XboxStreamActivity.start(context, console)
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

/**
 * The dashboard's Xbox section: the consoles as tiles, one press from their stream. The notice,
 * signing in and the account stay on [XboxScreen], which the last tile (or the only one) opens.
 */
@Composable
internal fun XboxPivot(state: AppState, unit: Dp) {
    val context = LocalContext.current
    val auth = remember { XboxAuth(context) }
    val prefs = remember { context.getSharedPreferences("kiwi_xbox", Context.MODE_PRIVATE) }
    val requester = remember { FocusRequester() }
    val ready = prefs.getBoolean("notice_accepted", false) && auth.isSignedIn
    var error by remember { mutableStateOf<String?>(null) }
    // Listed again each time the section shows or the app comes back (a stream may have woken the console).
    LaunchedEffect(ready, state.resumeTick) {
        if (!ready) return@LaunchedEffect
        try {
            state.xboxConsoles = XboxRemotePlay(auth.homeGrant()).consoles()
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = when (e) {
                is XboxAuth.SignInRequired -> context.getString(R.string.xbox_sign_in_again)
                else -> context.getString(R.string.xbox_error, e.message ?: e.javaClass.simpleName)
            }
        }
    }
    val big = unit * 2 + TILE_GAP
    val consoles = state.xboxConsoles.takeIf { ready }
    // The tile focused last if it is still here, else the first one. The placeholder shown while
    // listing keeps no key, so the first console gets the focus once the list arrives.
    val keys = consoles.orEmpty().map { "xbox:${it.serverId}" } + "xbox:account"
    val focusKey = state.focusKey?.takeIf { it in keys } ?: keys.first()
    fun focusOf(key: String) = if (key == focusKey) requester else null
    val open = { state.screen = Screen.Xbox }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(TILE_GAP), contentPadding = LANE) {
        when {
            // Not signed in yet: a single way in, to the notice and the sign-in.
            !ready -> item {
                ActionTile(
                    stringResource(R.string.xbox_title), stringResource(R.string.xbox_tile_desc), big, big, Kiwi.GreenDeep,
                    focusRequester = requester, onFocused = { state.focusKey = "xbox:account" },
                    onClick = open,
                )
            }
            consoles.isNullOrEmpty() -> item {
                val text = error ?: stringResource(if (consoles == null) R.string.xbox_loading else R.string.xbox_no_consoles)
                ActionTile(
                    stringResource(R.string.xbox_title), text, big, big, Kiwi.Slate,
                    focusRequester = requester,
                    onClick = open,
                )
            }
            else -> {
                items(consoles, key = { it.serverId }) { console ->
                    val key = "xbox:${console.serverId}"
                    ConsolePivotTile(console, big, focusOf(key), { state.focusKey = key }) {
                        if (console.canConnect) XboxStreamActivity.start(context, console)
                    }
                }
                item {
                    ActionTile(
                        stringResource(R.string.xbox_account), error ?: stringResource(R.string.xbox_account_desc),
                        unit * 1.5f, big, Kiwi.Slate,
                        focusRequester = focusOf("xbox:account"), onFocused = { state.focusKey = "xbox:account" },
                        onClick = open,
                    )
                }
            }
        }
    }
    InitialFocus(requester, consoles?.size)
}

@Composable
private fun ConsolePivotTile(
    console: XboxRemotePlay.Console,
    size: Dp,
    focusRequester: FocusRequester?,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    MetroTile(
        size, size, if (console.canConnect) Kiwi.GreenDeep else Kiwi.Slate, onClick,
        focusRequester = focusRequester, onFocused = onFocused,
    ) {
        Column(Modifier.align(Alignment.BottomStart).padding(18.dp)) {
            Text(console.name, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Light, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(consoleStatus(console), color = Color.White.copy(alpha = 0.85f), fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun consoleStatus(console: XboxRemotePlay.Console): String {
    val power = when (console.powerState) {
        "On" -> stringResource(R.string.xbox_power_on)
        "ConnectedStandby" -> stringResource(R.string.xbox_power_standby)
        "Off", "Shutdown" -> stringResource(R.string.xbox_power_off)
        else -> console.powerState
    }
    return listOfNotNull(console.model, power, stringResource(R.string.xbox_remote_off).takeIf { !console.streamingEnabled })
        .joinToString(" · ")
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
    MetroTile(
        620.dp, 72.dp, if (console.canConnect) Kiwi.GreenDeep else Kiwi.Slate, onClick,
        focusRequester = focusRequester,
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.Center) {
            Text(console.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                consoleStatus(console),
                color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp,
            )
        }
    }
}
