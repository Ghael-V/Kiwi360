// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox.stream

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiwi360.frontend.overlay.PadButtons
import dev.kiwi360.frontend.overlay.VirtualGamepad
import dev.kiwi360.frontend.overlay.VirtualPadState
import dev.kiwi360.frontend.ui.Kiwi
import dev.kiwi360.frontend.ui.KiwiFont
import jp.xenia.emulator.R

/** When the stream shows the on-screen gamepad: kept in the "kiwi_xbox" preferences as [PREF]. */
internal object XboxTouchMode {
    const val PREF = "touch_mode"
    const val AUTO = "auto" // only while no physical gamepad is there
    const val ALWAYS = "always"
    const val NEVER = "never"
}

/**
 * What the stream draws over the video: the emulator's on-screen gamepad, sent as the console's
 * gamepad, and the prompt to leave. Its ☰ asks to leave: there is no game menu here, and holding
 * View + Menu together is awkward on glass.
 */
@Composable
internal fun XboxStreamOverlay(
    showPad: Boolean,
    exitAsked: Boolean,
    onPad: (XboxGamepadState) -> Unit,
    onAskExit: () -> Unit,
    onExit: () -> Unit,
    onStay: () -> Unit,
) {
    ProvideTextStyle(TextStyle(fontFamily = KiwiFont)) {
        Box(Modifier.fillMaxSize()) {
            if (showPad) VirtualGamepad(onState = { onPad(it.toXbox()) }, onMenu = onAskExit)
            if (exitAsked) ExitPrompt(onExit, onStay)
        }
    }
}

@Composable
private fun ExitPrompt(onExit: () -> Unit, onStay: () -> Unit) {
    // The scrim takes every touch, so the pad under it gets none; a tap outside the panel stays.
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).pointerInput(Unit) { detectTapGestures { onStay() } },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(420.dp).clip(RoundedCornerShape(4.dp)).background(Kiwi.Slate)
                .pointerInput(Unit) { detectTapGestures { } }.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.xbox_stream_exit_title), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Light)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PromptButton(stringResource(R.string.xbox_stream_exit), "A", Kiwi.ButtonB, onExit)
                PromptButton(stringResource(R.string.xbox_stream_stay), "B", Kiwi.GreenDeep, onStay)
            }
        }
    }
}

@Composable
private fun PromptButton(text: String, button: String, color: Color, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(2.dp)).background(color).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // The gamepad answers too: A leaves, B stays.
        Box(Modifier.size(24.dp).clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.25f)), Alignment.Center) {
            Text(button, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Text(text, color = Color.White, fontSize = 18.sp)
    }
}

/** XInput bits and units, as the emulator takes them, to the protocol's. */
internal fun VirtualPadState.toXbox(): XboxGamepadState {
    var bits = 0
    for ((pad, xbox) in BUTTONS) if (buttons and pad != 0) bits = bits or xbox
    return XboxGamepadState(
        buttons = bits,
        leftTrigger = leftTrigger / 255f,
        rightTrigger = rightTrigger / 255f,
        // Both put +Y up.
        leftX = leftX / 32767f,
        leftY = leftY / 32767f,
        rightX = rightX / 32767f,
        rightY = rightY / 32767f,
    )
}

private val BUTTONS = listOf(
    PadButtons.DPAD_UP to XboxButtons.DPAD_UP,
    PadButtons.DPAD_DOWN to XboxButtons.DPAD_DOWN,
    PadButtons.DPAD_LEFT to XboxButtons.DPAD_LEFT,
    PadButtons.DPAD_RIGHT to XboxButtons.DPAD_RIGHT,
    PadButtons.START to XboxButtons.MENU,
    PadButtons.BACK to XboxButtons.VIEW,
    PadButtons.LEFT_THUMB to XboxButtons.LEFT_THUMB,
    PadButtons.RIGHT_THUMB to XboxButtons.RIGHT_THUMB,
    PadButtons.LEFT_SHOULDER to XboxButtons.LEFT_SHOULDER,
    PadButtons.RIGHT_SHOULDER to XboxButtons.RIGHT_SHOULDER,
    PadButtons.A to XboxButtons.A,
    PadButtons.B to XboxButtons.B,
    PadButtons.X to XboxButtons.X,
    PadButtons.Y to XboxButtons.Y,
)
