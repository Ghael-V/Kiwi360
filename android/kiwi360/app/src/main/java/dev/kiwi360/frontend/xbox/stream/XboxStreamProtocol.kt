// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-FileCopyrightText: Copyright (c) 2026 Ricardex742 (xCloudNative, MIT)
// SPDX-License-Identifier: MIT

package dev.kiwi360.frontend.xbox.stream

import android.util.Log
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Drives the four data channels of a Remote Play session. The peer connection calls
 * [onChannelOpen]/[onChannelMessage]; this class sends through [send] (binary=false: UTF-8 text,
 * binary=true: bytes).
 *
 * Threading: every public method is thread-safe. [send] is only ever called from one internal
 * sender thread, never while this class holds its lock, and in the order the messages were produced
 * (handshake, `gamepadChanged` and gamepad reports stay ordered). After [close] it may still be
 * called once by a send already in flight, so it must tolerate a disposed channel.
 *
 * Listener threads: [Listener.onReady] and [Listener.onServerDisconnect] come on the sender thread
 * (the disconnect only after its acknowledgement has been sent); [Listener.onRumble] comes on the
 * thread that called [onChannelMessage].
 */
class XboxStreamProtocol(
    videoWidth: Int,
    videoHeight: Int,
    private val send: (label: String, data: ByteBuffer, binary: Boolean) -> Unit,
    private val listener: Listener,
) {
    interface Listener {
        /** Handshake done and slot 0 registered: input is accepted. */
        fun onReady()

        fun onRumble(index: Int, lowMotor: Float, highMotor: Float, leftTrigger: Float, rightTrigger: Float, durationMs: Int)

        /** Session ended by the console/service; [reason] is the wire reason, e.g. "KickForClosedGame". */
        fun onServerDisconnect(reason: String)

        /** A send failed or the input thread died. The session should be torn down. */
        fun onProtocolError(message: String) {}
    }

    /**
     * Optional: the input channel's `DataChannel.bufferedAmount()`, for the input thread's
     * backpressure. Called without this class's lock held.
     */
    @Volatile var inputBufferedAmount: () -> Long = { 0L }

    /** The server's input coordinate space (ServerMetadata), once received. */
    @Volatile var serverInputSize: Pair<Int, Int>? = null
        private set

    private val lock = Any()
    private val handshake = XboxChannelHandshake(resolutionAlias(videoHeight)).apply {
        displayDimensions = runCatching {
            XboxDisplayDimensions.fromPixels(videoWidth, videoHeight, videoWidth, videoHeight, Float.NaN, Float.NaN)
        }.getOrNull()
    }

    // Slot 0 is always present: the startup registration owns it.
    private val gamepads = mutableMapOf(0 to XboxGamepadState())
    private val connections = XboxGamepadConnections { handshake.gamepadSync.registered }
    private var pump: XboxInputPump? = null
    private var inputStarted = false
    private var ready = false
    private var ended = false

    @Volatile private var closed = false

    private val pendingInputBytes = AtomicLong()

    @Volatile private var senderThread: Thread? = null
    private val sender = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "Kiwi360-XboxSend").apply {
            isDaemon = true
            senderThread = this
        }
    }.apply {
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        setContinueExistingPeriodicTasksAfterShutdownPolicy(false)
    }

    fun onChannelOpen(label: String) {
        synchronized(lock) {
            if (closed) return
            dispatch(handshake.onOpen(label))
        }
    }

    fun onChannelMessage(label: String, data: ByteBuffer, binary: Boolean) {
        if (closed) return
        if (label == XboxChannels.INPUT && binary) {
            val report = XboxInputReport.parse(data) ?: return
            if (report.width != null && report.height != null) serverInputSize = report.width to report.height
            report.rumble?.let { r ->
                listener.onRumble(
                    r.player, r.strong / 100f, r.weak / 100f, r.leftTrigger / 100f, r.rightTrigger / 100f, r.durationMs,
                )
            }
            return
        }
        if (label != XboxChannels.MESSAGE || binary || data.remaining() > 8192) return
        val bytes = ByteArray(data.remaining()).also { data.duplicate().get(it) }
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8).trimEnd('\u0000')) }.getOrNull() ?: return
        synchronized(lock) {
            if (closed) return
            if (json.optString("type") == "HandshakeAck") {
                dispatch(handshake.onHandshakeAck())
                return
            }
            val result = handshake.sessionMessages.receive(json)
            dispatch(result.replies)
            val notice = result.disconnect ?: return
            Log.i(TAG, "Server disconnect: ${notice.wire}" + (notice.hresult?.let { " hr=0x" + it.toUInt().toString(16) } ?: ""))
            if (!notice.terminal || ended) return
            ended = true
            handshake.gamepadSync.close()
            pump?.requestStop()
            // After the acknowledgement: the listener will likely close the session.
            execute { listener.onServerDisconnect(notice.wire) }
        }
    }

    /** Called whenever a pad changes; the input thread sends it (see XboxInputPump). */
    fun setGamepad(index: Int, state: XboxGamepadState) {
        require(index in 0..3)
        synchronized(lock) {
            if (closed || ended) return
            val added = index !in gamepads
            if (added && index != 0 && ready && !connections.add(index) { sendGamepadChanged(index, true) }) return
            gamepads[index] = state
            pump?.update(state, index)
        }
    }

    fun setGamepadConnected(index: Int, connected: Boolean) {
        require(index in 0..3)
        if (connected) {
            synchronized(lock) { if (index in gamepads) return }
            setGamepad(index, XboxGamepadState())
            return
        }
        synchronized(lock) {
            if (closed || ended) return
            // Slot 0 stays registered; it only goes neutral.
            if (index == 0) {
                gamepads[0] = XboxGamepadState()
                pump?.update(XboxGamepadState(), 0)
                return
            }
            if (index !in gamepads) return
            if (ready && !connections.remove(index) { sendGamepadChanged(index, false) }) return
            gamepads.remove(index)
            pump?.remove(index)
        }
    }

    /** Releases every pad (focus loss, pause). */
    fun resetInput() {
        synchronized(lock) {
            if (closed) return
            gamepads.replaceAll { _, _ -> XboxGamepadState() }
            pump?.resetGamepads()
        }
    }

    /** Asks the console's encoder for an IDR frame. */
    fun requestKeyframe() {
        synchronized(lock) {
            if (closed || !handshake.isOpen(XboxChannels.CONTROL)) return
            enqueue(XboxChannelHandshake.keyframeRequest())
        }
    }

    /** Real presentation size; sent now if the session is configured, otherwise at the handshake. */
    fun setDisplayDimensions(dimensions: XboxDisplayDimensions) {
        synchronized(lock) {
            if (closed || handshake.displayDimensions == dimensions) return
            handshake.displayDimensions = dimensions
            if (handshake.ready) enqueue(XboxChannelHandshake.dimensions(dimensions))
        }
    }

    fun close() {
        val stopping = synchronized(lock) {
            if (closed) return
            closed = true
            handshake.gamepadSync.close()
            pump.also { pump = null }
        }
        stopping?.close()
        sender.shutdownNow()
        // Bounded: a send in flight may be waiting for the WebRTC thread that is calling us.
        if (Thread.currentThread() !== senderThread) {
            runCatching { sender.awaitTermination(200, TimeUnit.MILLISECONDS) }
        }
    }

    // --- Under the lock ---

    private fun dispatch(messages: List<XboxOutgoing>) {
        if (closed) return
        messages.forEach(::enqueue)
        // Only the batch carrying the ClientMetadata creates the input thread; it starts later,
        // once slot 0 is registered, and buffers real input until then.
        if (!inputStarted && messages.any { it.label == XboxChannels.INPUT && it.binary }) {
            inputStarted = true
            pump = XboxInputPump(
                lock = lock,
                bufferedBytes = { if (closed) Long.MAX_VALUE else pendingInputBytes.get() + safeBufferedAmount() },
                emit = { packet -> enqueue(XboxOutgoing(XboxChannels.INPUT, packet, true)) },
                onFailure = { error -> failure("input thread: ${error.javaClass.simpleName}") },
                initialGamepads = gamepads.keys.toSet(),
            ).also { p -> gamepads.forEach { (index, state) -> p.update(state, index) } }
        }
    }

    private fun sendGamepadChanged(index: Int, added: Boolean): Boolean {
        enqueue(XboxChannelHandshake.gamepadChanged(index, added))
        return true
    }

    private fun enqueue(message: XboxOutgoing) {
        val size = message.bytes.size.toLong()
        val input = message.label == XboxChannels.INPUT
        if (input) pendingInputBytes.addAndGet(size)
        val queued = execute {
            try {
                if (!closed) send(message.label, ByteBuffer.wrap(message.bytes), message.binary)
            } catch (error: Exception) {
                if (!closed) failure("send on ${message.label}: ${error.javaClass.simpleName}")
                return@execute
            } finally {
                if (input) pendingInputBytes.addAndGet(-size)
            }
            afterSent(message)
        }
        if (!queued && input) pendingInputBytes.addAndGet(-size)
    }

    // --- On the sender thread ---

    private fun afterSent(message: XboxOutgoing) {
        var nowReady = false
        synchronized(lock) {
            if (closed || ended) return
            when (handshake.gamepadSync.sent(message)) {
                XboxGamepadStartupSync.Sent.REMOVAL -> handshake.gamepadSync.remainingMs()?.let(::scheduleSync)
                XboxGamepadStartupSync.Sent.ADDITION -> nowReady = startInputDelivery()
                XboxGamepadStartupSync.Sent.NONE -> Unit
            }
        }
        if (nowReady) listener.onReady()
    }

    private fun scheduleSync(delayMs: Long) {
        try {
            val due = Runnable {
                synchronized(lock) {
                    if (closed || ended) return@Runnable
                    val remaining = handshake.gamepadSync.remainingMs() ?: return@Runnable
                    if (remaining > 0) scheduleSync(remaining) else dispatch(handshake.onGamepadSyncDue())
                }
            }
            sender.schedule(due, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    /** Under the lock. Announces slot 0 first, then secondary slots, then starts the reports. */
    private fun startInputDelivery(): Boolean {
        if (closed || ended || ready || !handshake.gamepadSync.registered) return false
        val p = pump ?: return false
        if (!connections.registerPending(gamepads.keys) { sendGamepadChanged(it, true) }) return false
        p.start()
        ready = true
        return true
    }

    private fun execute(task: () -> Unit): Boolean = try {
        sender.execute { task() }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun safeBufferedAmount(): Long = try {
        inputBufferedAmount().coerceIn(0L, Int.MAX_VALUE.toLong())
    } catch (_: Exception) {
        0L
    }

    private fun failure(message: String) {
        Log.w(TAG, "Protocol error: $message")
        listener.onProtocolError(message)
    }

    private companion object {
        const val TAG = "Kiwi360-Xbox"

        fun resolutionAlias(videoHeight: Int): String = when {
            videoHeight <= 720 -> "720"
            videoHeight <= 1080 -> "1080"
            else -> "1440"
        }
    }
}
