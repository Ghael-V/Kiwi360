// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox.stream

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import dev.kiwi360.frontend.library.Library
import dev.kiwi360.frontend.overlay.PhysicalGamepadWatcher
import dev.kiwi360.frontend.xbox.XboxAuth
import dev.kiwi360.frontend.xbox.XboxRemotePlay
import jp.xenia.emulator.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.nio.ByteBuffer

/**
 * Remote Play to the user's console, full screen: starts the session, connects WebRTC, shows the
 * video, plays the audio and sends the gamepad: a physical one, or the emulator's on-screen one
 * (by default only while there is no physical pad). Ends the session when it closes.
 *
 * To leave: hold View + Menu for a second, or the system Back (gesture or a non-gamepad key). With
 * the on-screen pad showing, Back and its ☰ ask first: a thumb on the left stick can swipe Back.
 */
class XboxStreamActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val eglBase: EglBase = EglBase.create()
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var status: TextView
    private lateinit var statsView: TextView
    /** The emulator's performance HUD option ("full", "fps" or "off"), which the stream follows too. */
    private var hudMode = "fps"

    private var client: XboxRemotePlay? = null
    private var session: XboxRemotePlay.Session? = null
    private var peer: XboxPeer? = null
    private var protocol: XboxStreamProtocol? = null
    private var gamepads: AndroidXboxGamepads? = null
    private var videoTrack: VideoTrack? = null
    private var firstFrameAtMs = 0L
    private var startedAtMs = 0L
    private var exitHeldSinceMs = 0L
    private var ending = false

    private lateinit var padWatcher: PhysicalGamepadWatcher
    private var touchMode = XboxTouchMode.AUTO
    private var physicalPad by mutableStateOf(false)
    private var exitAsked by mutableStateOf(false)
    private val showPad: Boolean
        get() = when (touchMode) {
            XboxTouchMode.ALWAYS -> true
            XboxTouchMode.NEVER -> false
            else -> !physicalPad
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        renderer = SurfaceViewRenderer(this).apply {
            init(
                eglBase.eglBaseContext,
                object : RendererCommon.RendererEvents {
                    override fun onFirstFrameRendered() {
                        runOnUiThread { onFirstFrame() }
                    }

                    override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                        Log.i(TAG, "Video: ${width}x$height")
                    }
                },
            )
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setEnableHardwareScaler(false)
        }
        root.addView(renderer, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        status = overlayText(18f).also {
            root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(24, 0, 0, 24) })
        }
        touchMode = getSharedPreferences("kiwi_xbox", Context.MODE_PRIVATE)
            .getString(XboxTouchMode.PREF, XboxTouchMode.AUTO) ?: XboxTouchMode.AUTO
        padWatcher = PhysicalGamepadWatcher(this) { physicalPad = it }
        physicalPad = padWatcher.connected
        hudMode = Library(this).hudMode
        // Top left with the on-screen pad, whose Back / ☰ / Start take the top centre.
        statsView = overlayText(11f).also {
            it.visibility = View.GONE
            root.addView(
                it,
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or if (showPad) Gravity.START else Gravity.END)
                    .apply { setMargins(12, 12, 12, 0) },
            )
        }
        root.addView(
            ComposeView(this).apply {
                setContent {
                    XboxStreamOverlay(
                        showPad = showPad,
                        exitAsked = exitAsked,
                        // The on-screen pad is player 1; it only shows when no physical pad has the slot.
                        onPad = { state -> protocol?.setGamepad(0, state) },
                        onAskExit = { exitAsked = true },
                        onExit = { finish() },
                        onStay = { exitAsked = false },
                    )
                }
            },
            FrameLayout.LayoutParams(-1, -1),
        )
        setContentView(root)
        hideSystemBars()
        val name = intent.getStringExtra(EXTRA_NAME) ?: "Xbox"
        val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
        val titleId = intent.getStringExtra(EXTRA_TITLE_ID)
        val target = when {
            serverId != null -> Target.Console(XboxRemotePlay.Console(serverId, name, intent.getStringExtra(EXTRA_MODEL), "On", true))
            titleId != null -> Target.Cloud(XboxRemotePlay.CloudTitle(titleId, null, name, null, false, emptySet()))
            else -> {
                finish()
                return
            }
        }
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(deviceListener, null)
        scope.launch { connect(target) }
    }

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) {
            gamepads?.onInputDeviceRemoved(deviceId)
        }
    }

    private fun overlayText(size: Float) = TextView(this).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
        setBackgroundColor(0x66000000)
        setPadding(12, 6, 12, 6)
    }

    private fun show(text: String) {
        status.visibility = View.VISIBLE
        status.text = text
    }

    /** What the stream plays: the user's console (Remote Play) or a game in the cloud. */
    private sealed interface Target {
        val name: String

        class Console(val console: XboxRemotePlay.Console) : Target {
            override val name get() = console.name
        }

        class Cloud(val title: XboxRemotePlay.CloudTitle) : Target {
            override val name get() = title.name
        }
    }

    private suspend fun connect(target: Target) {
        startedAtMs = SystemClock.elapsedRealtime()
        try {
            show(getString(R.string.xbox_starting, target.name))
            val auth = XboxAuth(this)
            val onState = { state: String -> runOnUiThread { show(stateText(target, state)) } }
            val (rp, s) = auth.withGrant(cloud = target is Target.Cloud) { grant ->
                val rp = XboxRemotePlay(grant).also { client = it }
                rp to when (target) {
                    is Target.Console -> rp.start(target.console, onState)
                    is Target.Cloud -> rp.startCloud(target.title, onState) { auth.transferToken() }
                }
            }
            session = s
            mark("provisioned")

            val events = PeerEvents()
            val p = withContext(Dispatchers.Default) { XboxPeer(this@XboxStreamActivity, eglBase, events) }
            peer = p
            val proto = XboxStreamProtocol(VIDEO_WIDTH, VIDEO_HEIGHT, { label, data, binary -> p.send(label, data, binary) }, events)
            proto.inputBufferedAmount = { p.bufferedAmount(XboxChannels.INPUT) }
            protocol = proto
            gamepads = AndroidXboxGamepads(
                onChange = { index, state -> proto.setGamepad(index, state) },
                onConnected = { index, connected -> proto.setGamepadConnected(index, connected) },
            )

            show(getString(if (showPad) R.string.xbox_stream_connecting_touch else R.string.xbox_stream_connecting))
            val (offer, local) = p.createOffer(XboxChannels.ALL.map { XboxPeer.ChannelSpec(it.label, it.protocol) })
            mark("offer (${local.size} candidates)")
            val answer = rp.negotiate(s, offer)
            p.setAnswer(answer.sdp)
            mark("answer (${p.videoCodec}, input v${answer.inputVersion})")
            val remote = rp.exchangeCandidates(s, local)
            p.addRemoteCandidates(remote)
            mark("remote candidates (${remote.size})")
            p.awaitConnected()
            mark("transport connected")
            scope.launch { keepAlive(rp, s) }
            scope.launch { sampleStats() }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "Stream failed: ${e.message}")
            fail(
                if (e is XboxAuth.SignInRequired) getString(R.string.xbox_sign_in_again)
                else getString(R.string.xbox_error, e.message ?: e.javaClass.simpleName),
            )
        }
    }

    /** A session state as the player reads it; the queue says how long it may take. */
    private fun stateText(target: Target, state: String): String {
        val name = state.substringBefore(':')
        val seconds = state.substringAfter(':', "").toIntOrNull()
        return when {
            name == "WaitingForResources" && target is Target.Cloud -> if (seconds != null && seconds > 0) {
                getString(R.string.xbox_cloud_queue_time, target.name, (seconds + 59) / 60)
            } else {
                getString(R.string.xbox_cloud_queue, target.name)
            }
            else -> "${target.name}: $name"
        }
    }

    private fun mark(step: String) {
        Log.i(TAG, "Stream +${SystemClock.elapsedRealtime() - startedAtMs} ms: $step")
    }

    private fun onFirstFrame() {
        if (firstFrameAtMs != 0L) return
        firstFrameAtMs = SystemClock.elapsedRealtime()
        mark("first frame")
        status.visibility = View.GONE
        if (hudMode != HUD_OFF) statsView.visibility = View.VISIBLE
    }

    /** Shows the error and leaves after a few seconds (the session is ended on the way out). */
    private fun fail(text: String) {
        if (ending) return
        ending = true
        show(text)
        scope.launch {
            delay(4000)
            finish()
        }
    }

    private suspend fun keepAlive(rp: XboxRemotePlay, s: XboxRemotePlay.Session) {
        while (scope.isActive) {
            delay(30_000)
            runCatching { rp.keepAlive(s) }.onFailure { Log.w(TAG, "Keepalive: ${it.message}") }
        }
    }

    // ---- Stats: what F1 measures (decode, jitter buffer, round trip, bitrate, loss). ----

    private var lastBytes = 0L
    private var lastStatsAtUs = 0.0
    private var lastDecoded = 0L
    private var lastDecodeTime = 0.0
    private var lastJitterDelay = 0.0
    private var lastJitterCount = 0L
    private var statsLogged = 0

    private suspend fun sampleStats() {
        while (scope.isActive) {
            delay(2000)
            peer?.stats { report ->
                val video = report.statsMap.values.firstOrNull {
                    it.type == "inbound-rtp" && it.members["kind"] == "video"
                } ?: return@stats
                val m = video.members
                fun num(key: String) = (m[key] as? Number)?.toDouble() ?: 0.0
                val now = video.timestampUs
                val bytes = num("bytesReceived").toLong()
                val decoded = num("framesDecoded").toLong()
                val decodeTime = num("totalDecodeTime")
                val jitterDelay = num("jitterBufferDelay")
                val jitterCount = num("jitterBufferEmittedCount").toLong()
                val seconds = (now - lastStatsAtUs) / 1e6
                val mbps = if (lastStatsAtUs > 0 && seconds > 0) (bytes - lastBytes) * 8 / seconds / 1e6 else 0.0
                val decodeMs = if (decoded > lastDecoded) (decodeTime - lastDecodeTime) * 1000 / (decoded - lastDecoded) else 0.0
                val jitterMs = if (jitterCount > lastJitterCount) {
                    (jitterDelay - lastJitterDelay) * 1000 / (jitterCount - lastJitterCount)
                } else 0.0
                lastBytes = bytes; lastStatsAtUs = now; lastDecoded = decoded; lastDecodeTime = decodeTime
                lastJitterDelay = jitterDelay; lastJitterCount = jitterCount
                val pair = report.statsMap.values.firstOrNull {
                    it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded"
                }
                val rttMs = ((pair?.members?.get("currentRoundTripTime") as? Number)?.toDouble() ?: 0.0) * 1000
                val line = String.format(
                    java.util.Locale.ROOT,
                    "%dx%d %s · %.0f fps · %.1f Mbps · decode %.1f ms · jitter %.0f ms · RTT %.0f ms · lost %d",
                    num("frameWidth").toInt(), num("frameHeight").toInt(), peer?.videoCodec ?: "?",
                    num("framesPerSecond"), mbps, decodeMs, jitterMs, rttMs, num("packetsLost").toLong(),
                )
                // The log keeps the whole line whatever the HUD shows.
                val shown = if (hudMode == HUD_FPS) String.format(java.util.Locale.ROOT, "%.0f fps", num("framesPerSecond")) else line
                runOnUiThread { statsView.text = shown }
                if (statsLogged++ % 5 == 0) Log.i(TAG, "Stats: $line")
            }
        }
    }

    // ---- Channels and transport. ----

    private inner class PeerEvents : XboxPeer.Events, XboxStreamProtocol.Listener {
        override fun onVideoTrack(track: VideoTrack) {
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                videoTrack = track
                track.addSink(renderer)
                mark("video track")
            }
        }

        override fun onChannelOpen(label: String) {
            protocol?.onChannelOpen(label)
        }

        override fun onChannelMessage(label: String, data: ByteBuffer, binary: Boolean) {
            protocol?.onChannelMessage(label, data, binary)
        }

        override fun onChannelClosed(label: String) {
            Log.i(TAG, "Channel closed: $label")
        }

        override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.DISCONNECTED) {
                runOnUiThread { if (firstFrameAtMs != 0L) show(getString(R.string.xbox_stream_lost)) }
            }
            if (state == PeerConnection.PeerConnectionState.FAILED) {
                runOnUiThread { fail(getString(R.string.xbox_stream_lost)) }
            }
            if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                runOnUiThread { if (firstFrameAtMs != 0L) status.visibility = View.GONE }
            }
        }

        override fun onReady() {
            mark("channels ready")
        }

        override fun onProtocolError(message: String) {
            Log.w(TAG, "Protocol: $message")
            runOnUiThread { fail(getString(R.string.xbox_stream_lost)) }
        }

        override fun onRumble(
            index: Int, lowMotor: Float, highMotor: Float, leftTrigger: Float, rightTrigger: Float, durationMs: Int,
        ) {
            rumble(lowMotor, highMotor, durationMs)
        }

        override fun onServerDisconnect(reason: String) {
            Log.i(TAG, "Console ended the stream: $reason")
            runOnUiThread { fail(getString(R.string.xbox_stream_ended, reason)) }
        }
    }

    // ---- Rumble: the gamepad's own motors if it has any, else the device's (handhelds). ----

    @Suppress("DEPRECATION") // InputDevice.getVibrator and VIBRATOR_SERVICE: still work, and minSdk is 30.
    private fun rumble(low: Float, high: Float, durationMs: Int) {
        val strength = maxOf(low, high).coerceIn(0f, 1f)
        val vibrator = gamepadVibrator() ?: (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator) ?: return
        if (!vibrator.hasVibrator()) return
        if (strength <= 0.01f || durationMs <= 0) {
            vibrator.cancel()
            return
        }
        val amplitude = (strength * 255).toInt().coerceIn(1, 255)
        vibrator.vibrate(VibrationEffect.createOneShot(durationMs.toLong().coerceAtMost(2000), amplitude))
    }

    @Suppress("DEPRECATION")
    private fun gamepadVibrator(): Vibrator? = InputDevice.getDeviceIds().asSequence()
        .mapNotNull { InputDevice.getDevice(it) }
        .filter { it.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD && !it.isVirtual }
        .map { it.vibrator }
        .firstOrNull { it.hasVibrator() }

    // ---- Input. ----

    private fun isGamepad(source: Int) =
        source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !isGamepad(event.source)) {
            if (event.action == KeyEvent.ACTION_UP) {
                when {
                    exitAsked -> exitAsked = false
                    showPad -> exitAsked = true
                    else -> finish()
                }
            }
            return true
        }
        if (exitAsked && (isGamepad(event.source) || KeyEvent.isGamepadButton(event.keyCode))) {
            // The prompt has the gamepad: A leaves, B stays; the console sees nothing meanwhile.
            if (event.action == KeyEvent.ACTION_UP) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER -> finish()
                    KeyEvent.KEYCODE_BUTTON_B -> exitAsked = false
                }
            }
            return true
        }
        if (isGamepad(event.source) || KeyEvent.isGamepadButton(event.keyCode)) {
            watchExitCombo(event)
            if (gamepads?.onKeyEvent(event) == true) return true
            // Never let a gamepad key fall through to the system (B would become Back).
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (isGamepad(event.source) && gamepads?.onMotionEvent(event) == true) return true
        return super.dispatchGenericMotionEvent(event)
    }

    private val heldForExit = mutableSetOf<Int>()

    /** View + Menu held together for a second ends the stream. */
    private fun watchExitCombo(event: KeyEvent) {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_BUTTON_SELECT && code != KeyEvent.KEYCODE_BUTTON_START) return
        if (event.action == KeyEvent.ACTION_DOWN) heldForExit += code else heldForExit -= code
        if (heldForExit.size == 2) {
            if (exitHeldSinceMs == 0L) {
                exitHeldSinceMs = SystemClock.uptimeMillis()
                val since = exitHeldSinceMs
                scope.launch {
                    delay(EXIT_HOLD_MS)
                    if (exitHeldSinceMs == since && heldForExit.size == 2) finish()
                }
            }
        } else {
            exitHeldSinceMs = 0L
        }
    }

    // ---- Window and lifecycle. ----

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onStop() {
        super.onStop()
        // Remote Play is not kept in the background: leaving the app ends the session.
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(deviceListener)
        if (::padWatcher.isInitialized) padWatcher.close()
        gamepads?.reset()
        protocol?.close()
        videoTrack?.let { track -> runCatching { track.removeSink(renderer) } }
        val p = peer
        val rp = client
        val s = session
        // Off the main thread: closing the peer joins WebRTC's threads; ending the session is HTTP.
        CoroutineScope(Dispatchers.IO + NonCancellable).launch {
            p?.close()
            if (rp != null && s != null) rp.stop(s)
        }
        renderer.release()
        eglBase.release()
        Log.i(TAG, "Stream closed")
    }

    companion object {
        private const val TAG = "Kiwi360-Xbox"
        private const val HUD_FPS = "fps"
        private const val HUD_OFF = "off"
        private const val EXTRA_SERVER_ID = "server_id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_MODEL = "model"
        private const val EXTRA_TITLE_ID = "title_id"
        private const val EXIT_HOLD_MS = 1000L

        // The honest Android profile asks for 720p (docs/XBOX_CLOUD_REMOTE.md §5).
        private const val VIDEO_WIDTH = 1280
        private const val VIDEO_HEIGHT = 720

        fun start(context: Context, console: XboxRemotePlay.Console) {
            context.startActivity(
                Intent(context, XboxStreamActivity::class.java)
                    .putExtra(EXTRA_SERVER_ID, console.serverId)
                    .putExtra(EXTRA_NAME, console.name)
                    .putExtra(EXTRA_MODEL, console.model),
            )
        }

        /** Plays [title] in Xbox Cloud Gaming. */
        fun start(context: Context, title: XboxRemotePlay.CloudTitle) {
            context.startActivity(
                Intent(context, XboxStreamActivity::class.java)
                    .putExtra(EXTRA_TITLE_ID, title.titleId)
                    .putExtra(EXTRA_NAME, title.name),
            )
        }
    }
}
