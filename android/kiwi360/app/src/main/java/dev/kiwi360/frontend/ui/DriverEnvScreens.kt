// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiwi360.frontend.drivers.DriverEnvironment
import dev.kiwi360.frontend.drivers.TURNIP_OPTIONS
import dev.kiwi360.frontend.library.Game
import dev.kiwi360.frontend.overlay.OnScreenKeyboard
import dev.kiwi360.frontend.overlay.keyboardHints
import jp.xenia.emulator.R

/** What a tile that opens the variables says of them. */
@Composable
internal fun driverEnvSummary(environment: DriverEnvironment): String =
    if (environment.isEmpty) stringResource(R.string.driver_env_none) else environment.toString()

/** The tile that opens [DriverEnvScreen], in the driver list and in a game's options. */
@Composable
internal fun DriverEnvTile(summary: String, own: Boolean, onClick: () -> Unit) {
    MetroTile(620.dp, 56.dp, if (own) Kiwi.GreenDeep else Kiwi.Slate, onClick) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalArrangement = Arrangement.Center) {
            Text(stringResource(R.string.driver_env_title), color = Color.White, fontSize = 17.sp)
            Text(
                summary, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The variables the GPU driver starts with: [game]'s own, or with no game the ones
 * every game without its own uses. A game's start as a copy of those.
 */
@Composable
internal fun DriverEnvScreen(state: AppState, game: Game?, onAdd: () -> Unit, onBack: () -> Unit) {
    val requester = remember { FocusRequester() }
    val own = remember(state.driverRevision) { game?.let { state.drivers.gameEnvironment(it.key) } }
    val environment = own ?: remember(state.driverRevision) { state.drivers.defaultEnvironment }
    val options = TURNIP_OPTIONS
    val others = environment.others(options)

    fun save(value: DriverEnvironment) {
        saveDriverEnv(state, game, value)
    }

    val title = stringResource(R.string.driver_env_title)
    SubScreen(
        if (game == null) title else game.name + " · " + title,
        listOf("A" to stringResource(R.string.hint_select)), onBack,
    ) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = LIST) {
            item {
                Text(
                    stringResource(
                        when {
                            game == null -> R.string.driver_env_note
                            own == null -> R.string.driver_env_note_follows
                            else -> R.string.driver_env_note_own
                        },
                    ),
                    color = Kiwi.InkSoft, fontSize = 14.sp, modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
            }
            itemsIndexed(options, key = { _, it -> it.variable + "=" + it.value }) { index, option ->
                val on = environment.has(option)
                EnvTile(
                    "${option.variable}=${option.value}", stringResource(option.description),
                    if (on) stringResource(R.string.opt_on) else "", on,
                    if (index == 0) requester else null,
                ) { save(environment.toggle(option)) }
            }
            items(others.entries.toList(), key = { "other:" + it.key }) { (name, value) ->
                EnvTile("$name=$value", stringResource(R.string.driver_env_remove), stringResource(R.string.opt_on), true, null) {
                    save(environment.withoutOthers(name, options))
                }
            }
            item {
                MetroTile(620.dp, 52.dp, Kiwi.Green, onAdd) {
                    Text(
                        "+  " + stringResource(R.string.driver_env_add), color = Color.White, fontSize = 18.sp,
                        modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 14.dp),
                    )
                }
            }
            if (own != null || (game == null && !environment.isEmpty)) {
                item {
                    MetroTile(
                        620.dp, 48.dp, Kiwi.Slate,
                        {
                            if (game != null) state.drivers.setGameEnvironment(game.key, null)
                            else state.drivers.defaultEnvironment = DriverEnvironment()
                            state.driverRevision++
                            // This tile goes away with it.
                            try {
                                requester.requestFocus()
                            } catch (_: IllegalStateException) {
                            }
                        },
                    ) {
                        Text(
                            stringResource(if (game != null) R.string.driver_env_follow else R.string.driver_env_clear),
                            color = Color.White, fontSize = 16.sp,
                            modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 14.dp),
                        )
                    }
                }
            }
        }
    }
    InitialFocus(requester)
}

private fun saveDriverEnv(state: AppState, game: Game?, value: DriverEnvironment) {
    if (game != null) state.drivers.setGameEnvironment(game.key, value)
    else state.drivers.defaultEnvironment = value
    state.driverRevision++
}

@Composable
private fun EnvTile(
    title: String, subtitle: String, value: String, on: Boolean,
    focusRequester: FocusRequester?, onClick: () -> Unit,
) {
    MetroTile(620.dp, 60.dp, if (on) Kiwi.GreenDeep else Kiwi.Slate, onClick, focusRequester = focusRequester) {
        Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    subtitle, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (value.isNotEmpty()) Text(value, color = Kiwi.GreenPale, fontSize = 17.sp)
        }
    }
}

/** Any other variable, typed as NAME=VALUE. */
@Composable
internal fun DriverEnvTextScreen(state: AppState, game: Game?, onBack: () -> Unit) {
    var error by remember { mutableStateOf(false) }
    // Its own B goes last, from SubScreen.
    SubScreen(stringResource(R.string.driver_env_add), keyboardHints().dropLast(1), onBack) {
        Column(Modifier.padding(start = LanePadding)) {
            Text(
                stringResource(if (error) R.string.driver_env_invalid else R.string.driver_env_rules),
                color = if (error) Kiwi.ButtonB else Kiwi.InkSoft, fontSize = 14.sp,
            )
            Spacer(Modifier.height(6.dp))
            OnScreenKeyboard(
                initial = "", maxLength = 200, symbols = "_=:/",
                onAccept = { text ->
                    val variable = DriverEnvironment.parseVariable(text)
                    if (variable == null) {
                        error = true
                    } else {
                        saveDriverEnv(state, game, state.drivers.environmentFor(game?.key).with(variable.first, variable.second))
                        onBack()
                    }
                },
            )
        }
    }
}
