// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.draw.clip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiwi360.frontend.xbox.XboxAuth
import dev.kiwi360.frontend.xbox.XboxCatalog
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
    class Ready(val grant: XboxAuth.Grant, val consoles: List<XboxRemotePlay.Console>) : XboxStage
    class Error(val text: String) : XboxStage
}

/**
 * Xbox (beta): sign in on Microsoft's page and list the user's consoles and cloud games; a console
 * opens its Remote Play stream, a game its cloud stream (XboxStreamActivity). Reached from the
 * dashboard's Xbox section and from Settings.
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
            auth.withGrant(cloud = false) { grant -> XboxStage.Ready(grant, XboxRemotePlay(grant).consoles()) }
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

    // The cloud games, for the list under the consoles.
    LaunchedEffect(stage is XboxStage.Ready) {
        if (stage is XboxStage.Ready) loadCloudGames(state, auth)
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
                        // Asked apart, after the consoles: the profile is one more call the list doesn't need.
                        val gamertag by produceState<String?>(null) { value = auth.gamertag() }
                        Paragraph(
                            gamertag?.let { stringResource(R.string.xbox_signed_in_as, it) }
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
                            // Another account may sign in next, with other games.
                            state.xboxCloud = null
                            state.xboxCloudCatalog = null
                            stage = XboxStage.SignedOut
                        }
                    }
                    // The cloud games after the account, so signing out stays near the top.
                    val cloud = state.xboxCloud
                    item {
                        Paragraph(
                            when {
                                cloud == null -> stringResource(R.string.xbox_cloud_loading)
                                cloud.isEmpty() -> stringResource(R.string.xbox_cloud_none)
                                else -> stringResource(R.string.xbox_cloud_games)
                            },
                        )
                    }
                    items(cloud.orEmpty(), key = { "xcloud:" + it.title.titleId }) { game ->
                        CloudRow(game) { XboxStreamActivity.start(context, game.title.copy(name = game.name)) }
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
    // Cancel stops the listing (the effect restarts and returns); retry starts it again.
    var cancelled by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    // Listed again each time the section shows or the app comes back (a stream may have woken the console).
    LaunchedEffect(ready, state.resumeTick, cancelled, attempt) {
        if (!ready || cancelled) return@LaunchedEffect
        try {
            state.xboxConsoles = auth.withGrant(cloud = false) { XboxRemotePlay(it).consoles() }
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
    // The cloud games, listed again each time (a game just played moves up).
    LaunchedEffect(ready, state.resumeTick) {
        if (ready) loadCloudGames(state, auth)
    }
    val big = unit * 2 + TILE_GAP
    val consoles = state.xboxConsoles.takeIf { ready }
    // Nothing to show yet: the tiles wait under a prompt, so a press meant for the placeholder can't
    // land on the console that replaces it. A list from before is shown while it is asked again.
    val loading = ready && consoles == null && error == null && !cancelled
    val cloud = state.xboxCloud.takeIf { ready && !loading }.orEmpty()
    val failed = ready && !loading && consoles == null
    // The tile focused last if it is still here, else the first one.
    val keys = listOfNotNull("xbox:retry".takeIf { failed }) + consoles.orEmpty().map { "xbox:${it.serverId}" } +
        "xbox:account" + cloud.map { "xcloud:${it.title.titleId}" }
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
            loading -> item {
                ActionTile(stringResource(R.string.xbox_title), stringResource(R.string.xbox_loading), big, big, Kiwi.Slate) { }
            }
            else -> {
                // Cancelled or failed with nothing listed: a way to ask again.
                if (failed) item {
                    ActionTile(
                        stringResource(R.string.xbox_retry),
                        error ?: stringResource(R.string.xbox_load_cancelled),
                        big, big, Kiwi.GreenDeep,
                        focusRequester = focusOf("xbox:retry"), onFocused = { state.focusKey = "xbox:retry" },
                    ) {
                        error = null
                        cancelled = false
                        attempt++
                    }
                }
                items(consoles.orEmpty(), key = { it.serverId }) { console ->
                    val key = "xbox:${console.serverId}"
                    ConsolePivotTile(console, big, focusOf(key), { state.focusKey = key }) {
                        if (console.canConnect) XboxStreamActivity.start(context, console)
                    }
                }
                item {
                    val text = error.takeIf { !failed } ?: stringResource(
                        // Said only when the list came back empty, not when it never came.
                        if (consoles?.isEmpty() == true) R.string.xbox_no_consoles else R.string.xbox_account_desc,
                    )
                    ActionTile(
                        stringResource(R.string.xbox_account), text,
                        unit * 1.5f, big, Kiwi.Slate,
                        focusRequester = focusOf("xbox:account"), onFocused = { state.focusKey = "xbox:account" },
                        onClick = open,
                    )
                }
                // The cloud games, two to a column, the ones played last first.
                items(cloud.chunked(2), key = { "xcloud:" + it.first().title.titleId }) { column ->
                    Column(verticalArrangement = Arrangement.spacedBy(TILE_GAP)) {
                        for (game in column) {
                            val key = "xcloud:${game.title.titleId}"
                            CloudTile(game, unit, focusOf(key), { state.focusKey = key }) {
                                XboxStreamActivity.start(context, game.title.copy(name = game.name))
                            }
                        }
                    }
                }
            }
        }
    }
    InitialFocus(requester, Triple(consoles?.size, cloud.size, loading))
    if (loading) {
        XboxLoadingPrompt(
            onPivot = { state.pivot = (state.pivot + it).coerceIn(0, PIVOT_SETTINGS) },
            onCancel = { cancelled = true },
        )
    }
}

/**
 * The Xbox section's first listing, over the dimmed dashboard: what is going on and a way out, for a
 * slow or broken connection. LB and RB still change the section.
 */
@Composable
private fun XboxLoadingPrompt(onPivot: (Int) -> Unit, onCancel: () -> Unit) {
    val requester = remember { FocusRequester() }
    Dialog(onCancel, DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(440.dp).clip(RoundedCornerShape(4.dp)).background(Kiwi.Slate)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.nativeKeyEvent.keyCode) {
                        AndroidKeyEvent.KEYCODE_BUTTON_L1 -> onPivot(-1)
                        AndroidKeyEvent.KEYCODE_BUTTON_R1 -> onPivot(1)
                        AndroidKeyEvent.KEYCODE_BUTTON_B -> onCancel()
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(Modifier.size(30.dp), color = Kiwi.GreenPale, strokeWidth = 3.dp)
                Text(stringResource(R.string.xbox_loading), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Light)
            }
            MetroTile(180.dp, 48.dp, Kiwi.ButtonB, onCancel, focusRequester = requester) {
                Row(
                    Modifier.align(Alignment.CenterStart).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // B cancels too.
                    Box(Modifier.size(22.dp).clip(RoundedCornerShape(11.dp)).background(Color.White.copy(alpha = 0.25f)), Alignment.Center) {
                        Text("B", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Text(stringResource(R.string.import_cancel), color = Color.White, fontSize = 17.sp)
                }
            }
        }
    }
    InitialFocus(requester)
}

/**
 * Lists the cloud games this account can play into [AppState.xboxCloud]: the catalog once per sign-in,
 * the recent ones on every call. On failure the list stays as it was (empty the first time): the
 * consoles still work without it.
 */
internal suspend fun loadCloudGames(state: AppState, auth: XboxAuth) {
    try {
        val (playable, recent) = auth.withGrant(cloud = true) { grant ->
            val rp = XboxRemotePlay(grant)
            val playable = state.xboxCloudCatalog
                ?: rp.titles().filter { it.entitled == true || it.freeToPlay }.also { state.xboxCloudCatalog = it }
            playable to runCatching { rp.recentTitleIds() }.getOrDefault(emptyList())
        }
        state.xboxCloud = cloudShelf(playable, recent, state.xboxCloud.orEmpty())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("Kiwi360-Xbox", "Cloud games: ${e.message ?: e.javaClass.simpleName}")
        if (state.xboxCloud == null) state.xboxCloud = emptyList()
    }
}

/** A cloud game as the Xbox section shows it: the catalog's name and cover when it has them. */
data class CloudGame(val title: XboxRemotePlay.CloudTitle, val name: String, val coverUrl: String?)

/**
 * The games of [playable] in the section's order: those of [recent] first, as played, then the rest
 * by name; at most [MAX_CLOUD_TILES]. Names and covers already in [previous] are kept, the rest are
 * asked of the catalog.
 */
private suspend fun cloudShelf(
    playable: List<XboxRemotePlay.CloudTitle>,
    recent: List<String>,
    previous: List<CloudGame>,
): List<CloudGame> {
    val byId = playable.associateBy { it.titleId }
    val ordered = (recent.mapNotNull { byId[it] } + playable.sortedBy { it.name.lowercase() })
        .distinctBy { it.titleId }.take(MAX_CLOUD_TILES)
    val known = previous.associateBy { it.title.titleId }
    val missing = ordered.filter { it.titleId !in known }.mapNotNull { it.productId }
    val products = if (missing.isEmpty()) emptyMap() else XboxCatalog.products(missing)
    return ordered.map { title ->
        known[title.titleId]?.copy(title = title) ?: products[title.productId].let { p ->
            CloudGame(title, p?.name ?: title.name, p?.tileUrl ?: p?.posterUrl)
        }
    }
}

private const val MAX_CLOUD_TILES = 60

@Composable
private fun CloudTile(
    game: CloudGame,
    size: Dp,
    focusRequester: FocusRequester?,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val cover = rememberCloudCover(game)
    MetroTile(
        size, size, tileColorForKey(game.title.titleId), onClick,
        focusRequester = focusRequester, onFocused = onFocused,
    ) { focused ->
        if (cover != null) {
            Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(
                game.name.take(1), color = Color.White.copy(alpha = 0.35f), fontSize = (size.value * 0.45f).sp,
                fontWeight = FontWeight.Light, modifier = Modifier.align(Alignment.Center),
            )
        }
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                // A solid band on the tile in focus, which says over light covers too that it plays in the cloud.
                .background(
                    if (focused) SolidColor(Color.Black.copy(alpha = 0.75f))
                    else Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f))),
                )
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            if (focused) {
                Text(
                    stringResource(R.string.xbox_cloud_tile), color = Kiwi.GreenPale, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(game.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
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
private fun CloudRow(game: CloudGame, onClick: () -> Unit) {
    val cover = rememberCloudCover(game)
    MetroTile(620.dp, 72.dp, tileColorForKey(game.title.titleId), onClick) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (cover != null) Image(cover, null, Modifier.size(72.dp), contentScale = ContentScale.Crop)
            Text(
                game.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
        }
    }
}

/** The game's cover, from the cache or the store; null while it comes or if there is none. */
@Composable
private fun rememberCloudCover(game: CloudGame): ImageBitmap? {
    val context = LocalContext.current
    val path by produceState<String?>(null, game.coverUrl) {
        value = game.coverUrl?.let { XboxCatalog.cachedImage(context, it)?.path }
    }
    return rememberImage(path, 400)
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
