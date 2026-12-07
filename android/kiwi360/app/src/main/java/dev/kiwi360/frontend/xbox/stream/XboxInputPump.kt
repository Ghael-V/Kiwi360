// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-FileCopyrightText: Copyright (c) 2026 Ricardex742 (xCloudNative, MIT)
// SPDX-License-Identifier: MIT

package dev.kiwi360.frontend.xbox.stream

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/** Preserves short button presses while coalescing analog motion into its latest position. */
internal class XboxGamepadInputBuffer {
    private class Edge(val buttons: Int, var leftTrigger: Float, var rightTrigger: Float, val queuedAtNs: Long)

    private var latest = XboxGamepadState()
    private val edges = ArrayDeque<Edge>()
    private var motionPending = false

    // The button state last sent and since when: each one stays at least MIN_EDGE_HOLD_NS on the
    // wire, or a tap shorter than the console's polling (60 Hz games) would never be seen.
    private var shown: Edge? = null
    private var shownSinceNs = 0L

    fun update(state: XboxGamepadState, nowNs: Long): Boolean {
        val edge = state.buttons != latest.buttons ||
            (state.leftTrigger > 0) != (latest.leftTrigger > 0) ||
            (state.rightTrigger > 0) != (latest.rightTrigger > 0)
        val motion = state.leftX != latest.leftX || state.leftY != latest.leftY ||
            state.rightX != latest.rightX || state.rightY != latest.rightY ||
            state.leftTrigger != latest.leftTrigger || state.rightTrigger != latest.rightTrigger
        motionPending = motionPending || motion
        // Strength changes within the same held press are analog motion, not a replay queue.
        if (state.leftTrigger > 0 && latest.leftTrigger > 0) {
            val pending = edges.descendingIterator()
            while (pending.hasNext()) {
                val e = pending.next()
                if (e.leftTrigger == 0f) break
                e.leftTrigger = state.leftTrigger
            }
        }
        if (state.rightTrigger > 0 && latest.rightTrigger > 0) {
            val pending = edges.descendingIterator()
            while (pending.hasNext()) {
                val e = pending.next()
                if (e.rightTrigger == 0f) break
                e.rightTrigger = state.rightTrigger
            }
        }
        latest = state
        if (edge) {
            if (edges.size == MAX_EDGES) edges.removeFirst()
            edges.addLast(Edge(state.buttons, state.leftTrigger, state.rightTrigger, nowNs))
        }
        return edge || motion
    }

    private fun holding(nowNs: Long) = shown != null && nowNs - shownSinceNs < MIN_EDGE_HOLD_NS

    fun hasUrgent(nowNs: Long): Boolean = (edges.isNotEmpty() && !holding(nowNs)) || motionPending

    fun next(nowNs: Long): XboxGamepadState {
        motionPending = false
        val held = shown
        if (held != null && holding(nowNs)) {
            return latest.copy(buttons = held.buttons, leftTrigger = held.leftTrigger, rightTrigger = held.rightTrigger)
        }
        expireEdges(nowNs)
        val edge = edges.pollFirst()
        if (edge == null) {
            shown = null
            return latest
        }
        shown = edge
        shownSinceNs = nowNs
        return latest.copy(buttons = edge.buttons, leftTrigger = edge.leftTrigger, rightTrigger = edge.rightTrigger)
    }

    fun expireEdges(nowNs: Long) {
        while (edges.peekFirst()?.let { nowNs - it.queuedAtNs > MAX_EDGE_AGE_NS } == true) edges.removeFirst()
    }

    fun discardBacklog() {
        edges.clear()
        shown = null
        motionPending = false
    }

    private companion object {
        const val MAX_EDGES = 8
        const val MAX_EDGE_AGE_NS = 100_000_000L
        const val MIN_EDGE_HOLD_NS = 33_000_000L // two frames at 60 Hz
    }
}

/**
 * Which slots the server knows. Slot 0 is reserved for the transport's startup registration and is
 * never removed. Guarded by XboxStreamProtocol's lock.
 */
internal class XboxGamepadConnections(private val primaryRegistered: () -> Boolean) {
    private val connected = mutableSetOf(0)

    fun add(index: Int, send: () -> Boolean): Boolean {
        require(index in 0..3)
        return index !in connected && primaryRegistered() && send() && connected.add(index)
    }

    /** Secondary pads must never win the initial attachment race against reserved player one. */
    fun registerPending(indices: Collection<Int>, send: (Int) -> Boolean): Boolean {
        if (!primaryRegistered()) return false
        for (index in indices.sorted()) {
            require(index in 0..3)
            if (index !in connected && !add(index) { send(index) }) return false
        }
        return true
    }

    fun remove(index: Int, send: () -> Boolean): Boolean {
        require(index in 0..3)
        return index != 0 && index in connected && send() && connected.remove(index)
    }
}

/**
 * Sends gamepad reports from its own thread, independent of UI and decoder load: one report per
 * period ([inputHz]) while any pad is active, and an early one as soon as a pad changes. Never
 * catches up by replaying old ticks. While the input channel is backed up, reports are skipped.
 *
 * [lock] is XboxStreamProtocol's lock; every state access and [emit] run under it, so the reports
 * stay ordered with `gamepadChanged`. [bufferedBytes] is called without the lock.
 */
internal class XboxInputPump(
    private val lock: Any,
    private val bufferedBytes: () -> Long,
    private val emit: (ByteArray) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    initialGamepads: Set<Int>,
    private val inputHz: Int = INPUT_HZ,
    private val clockNs: () -> Long = System::nanoTime,
) {
    init {
        require(inputHz in 60..INPUT_HZ)
    }

    private val running = AtomicBoolean(false)
    private val buffers = Array(4) { XboxGamepadInputBuffer() }
    private val active = initialGamepads.toMutableSet()

    @Volatile private var thread: Thread? = null

    /** Under the lock. */
    fun update(state: XboxGamepadState, index: Int) {
        require(index in 0..3)
        active.add(index)
        if (buffers[index].update(state, clockNs())) thread?.let(LockSupport::unpark)
    }

    /** Under the lock. */
    fun remove(index: Int) {
        active.remove(index)
        buffers[index].update(XboxGamepadState(), clockNs())
        buffers[index].discardBacklog()
    }

    /** Under the lock. */
    fun resetGamepads() {
        val neutral = XboxGamepadState()
        for (index in active) {
            buffers[index].update(neutral, clockNs())
            buffers[index].discardBacklog()
        }
        thread?.let(LockSupport::unpark)
    }

    fun start() {
        check(running.compareAndSet(false, true))
        thread = Thread({
            try {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
                loop()
            } catch (error: Exception) {
                if (running.get()) onFailure(error)
            } finally {
                running.set(false)
            }
        }, "Kiwi360-XboxInput").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop() {
        val period = 1_000_000_000L / inputHz
        val started = clockNs()
        var deadline = started
        var sequence = 1 // ClientMetadata has already used sequence 0.
        var backpressured = false
        val states = HashMap<Int, XboxGamepadState>(4)
        while (running.get()) {
            val now = clockNs()
            val urgent = synchronized(lock) { active.any { buffers[it].hasUrgent(now) } }
            if (now < deadline && (backpressured || !urgent)) {
                LockSupport.parkNanos(deadline - now)
                continue
            }
            val queued = bufferedBytes()
            val pads = synchronized(lock) { active.size }
            val maximum = maxOf(MAX_BUFFERED_BYTES, 2L * XboxGamepadPacket.size(pads))
            if (queued >= maximum) {
                backpressured = true
                synchronized(lock) { active.forEach { buffers[it].expireEdges(now) } }
            } else {
                backpressured = false
                synchronized(lock) {
                    if (running.get()) {
                        for (index in buffers.indices) {
                            if (index in active) states[index] = buffers[index].next(now) else states.remove(index)
                        }
                        if (states.isNotEmpty()) {
                            emit(XboxGamepadPacket.encode(states, sequence++, (now - started) / 1_000_000.0))
                        }
                    }
                }
            }
            // An urgent state always resumes the regular schedule from a longer wait.
            deadline = if (now >= deadline) now + period else minOf(deadline, now + period)
        }
    }

    fun requestStop() {
        running.set(false)
        thread?.let(LockSupport::unpark)
    }

    /** Stops and waits a bounded time; never call it while holding the lock. */
    fun close(timeoutMs: Long = 200) {
        requestStop()
        thread?.takeIf { it !== Thread.currentThread() }?.join(timeoutMs)
    }

    companion object {
        const val INPUT_HZ = 250

        // At most two reports queued locally before suppressing additional state snapshots.
        const val MAX_BUFFERED_BYTES = 2 * 38L
    }
}
