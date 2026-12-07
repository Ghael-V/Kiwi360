// SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
// SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0

package dev.kiwi360.frontend.xbox.stream

import android.content.Context
import android.media.AudioAttributes
import android.util.Log
import dev.kiwi360.frontend.xbox.XboxRemotePlay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.NetworkMonitor
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The WebRTC side of a Remote Play session: a receive-only peer (Opus audio, H.264 video) with the
 * four data channels the console expects. Signalling (SDP and ICE over gssv) is the caller's;
 * what goes over the channels is [XboxStreamProtocol]'s.
 *
 * The peer layout is the one the open clients use (Greenlight, xCloudNative): Unified Plan, one
 * bundled transport, RTCP multiplexed, audio then video, H.264 only for video.
 */
class XboxPeer(context: Context, val eglBase: EglBase, private val events: Events) {
    interface Events {
        fun onVideoTrack(track: VideoTrack)
        fun onChannelOpen(label: String)
        fun onChannelMessage(label: String, data: ByteBuffer, binary: Boolean)
        fun onChannelClosed(label: String)
        fun onConnectionState(state: PeerConnection.PeerConnectionState)
    }

    /** A channel the console expects, with the sub-protocol name it checks. */
    data class ChannelSpec(val label: String, val protocol: String)

    private val closed = AtomicBoolean(false)
    private val audio: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private var pc: PeerConnection? = null
    private val channels = ConcurrentHashMap<String, DataChannel>()
    private val candidates = mutableListOf<IceCandidate>()
    @Volatile private var gathered = CompletableDeferred<Unit>()
    private val connected = CompletableDeferred<Unit>()

    /** The H.264 profile the console chose, from its answer, for the stats line. */
    var videoCodec: String = "?"
        private set

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions(),
        )
        audio = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseStereoOutput(true)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
            )
            .createAudioDeviceModule()
        // Receive only: no microphone is ever opened (the chat channel stays unused in F1).
        audio.setMicrophoneMute(true)
        // WebRTC starts Android's network monitor only while a peer gathers. Started cold, it can
        // report the Wi-Fi a moment after gathering has ended with no network at all (about one
        // start in three on the Odin 3). Kept running for the peer's life, it knows the networks
        // before gathering asks.
        NetworkMonitor.getInstance().startMonitoring(context.applicationContext, "")
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            // Hardware (MediaCodec) H.264 first, software fallback.
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .createPeerConnectionFactory()
    }

    /**
     * Builds the peer and returns our SDP offer with the local candidates gathered for it.
     *
     * If gathering ends with no candidate (the network going away for a moment), the peer is built
     * again, a little later.
     */
    suspend fun createOffer(specs: List<ChannelSpec>): Pair<String, List<XboxRemotePlay.Candidate>> {
        repeat(OFFER_ATTEMPTS) { attempt ->
            offerOnce(specs)?.let { return it }
            Log.w(TAG, "ICE_LOCAL: no network candidates (attempt ${attempt + 1} of $OFFER_ATTEMPTS)")
            discardPeer()
            delay(OFFER_RETRY_MS * (attempt + 1))
        }
        error("ICE_LOCAL: no network candidates")
    }

    /** Drops a peer that gathered nothing, so the next attempt starts clean. */
    private fun discardPeer() {
        channels.values.forEach {
            it.unregisterObserver()
            it.dispose()
        }
        channels.clear()
        pc?.dispose()
        pc = null
        synchronized(candidates) { candidates.clear() }
        gathered = CompletableDeferred()
    }

    /** One try at [createOffer]: null if no candidate was gathered. */
    private suspend fun offerOnce(specs: List<ChannelSpec>): Pair<String, List<XboxRemotePlay.Candidate>>? {
        val config = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()),
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val peer = factory.createPeerConnection(config, observer) ?: error("TRANSPORT: no PeerConnection")
        pc = peer
        val receive = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, receive)
        val video = peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, receive)
        video.setCodecPreferences(videoCodecs())
        specs.forEach { spec ->
            val channel = peer.createDataChannel(
                spec.label,
                DataChannel.Init().apply {
                    ordered = true
                    protocol = spec.protocol
                },
            ) ?: error("CHANNELS: could not create ${spec.label}")
            channels[spec.label] = channel
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    if (closed.get()) return
                    when (channel.state()) {
                        DataChannel.State.OPEN -> events.onChannelOpen(spec.label)
                        DataChannel.State.CLOSED -> events.onChannelClosed(spec.label)
                        else -> Unit
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (!closed.get()) events.onChannelMessage(spec.label, buffer.data, buffer.binary)
                }
            })
        }
        val offer = CompletableDeferred<SessionDescription>()
        peer.createOffer(object : Sdp() {
            override fun onCreateSuccess(description: SessionDescription?) {
                if (description != null) offer.complete(description) else offer.completeExceptionally(IllegalStateException("SDP: empty offer"))
            }

            override fun onCreateFailure(error: String?) {
                offer.completeExceptionally(IllegalStateException("SDP: createOffer failed: $error"))
            }
        }, MediaConstraints())
        val description = withTimeout(10_000) { offer.await() }
        setDescription("SDP_LOCAL") { peer.setLocalDescription(it, description) }
        // Host candidates come at once; STUN may never answer on some networks: use what we have.
        withTimeoutOrNull(8_000) { gathered.await() }
        val local = synchronized(candidates) { candidates.toList() }
        if (local.isEmpty()) return null
        return description.description to local.map { XboxRemotePlay.Candidate(it.sdpMid, it.sdpMLineIndex, it.sdp) }
    }

    suspend fun setAnswer(sdp: String) {
        val peer = pc ?: error("TRANSPORT: no PeerConnection")
        videoCodec = answerVideoCodec(sdp)
        setDescription("SDP_REMOTE") { peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
    }

    fun addRemoteCandidates(remote: List<XboxRemotePlay.Candidate>) {
        val peer = pc ?: error("TRANSPORT: no PeerConnection")
        remote.forEach { peer.addIceCandidate(IceCandidate(it.sdpMid, it.sdpMLineIndex, it.sdp)) }
    }

    /** Waits for the transport (ICE and DTLS) to connect. */
    suspend fun awaitConnected(timeoutMs: Long = 20_000) = withTimeout(timeoutMs) { connected.await() }

    /** Sends on a channel; false when it is not open (or the session has ended). */
    fun send(label: String, data: ByteBuffer, binary: Boolean): Boolean {
        if (closed.get()) return false
        val channel = channels[label] ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false
        return channel.send(DataChannel.Buffer(data, binary))
    }

    /** Bytes queued on a channel and not yet sent (0 when it is gone). */
    fun bufferedAmount(label: String): Long =
        if (closed.get()) 0L else runCatching { channels[label]?.bufferedAmount() ?: 0L }.getOrDefault(0L)

    fun stats(callback: (RTCStatsReport) -> Unit) {
        if (!closed.get()) pc?.getStats { if (!closed.get()) callback(it) }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected.cancel()
        gathered.cancel()
        channels.values.forEach { runCatching { it.unregisterObserver(); it.close(); it.dispose() } }
        channels.clear()
        pc?.let { runCatching { it.close(); it.dispose() } }
        pc = null
        runCatching { factory.dispose() }
        runCatching { audio.release() }
        runCatching { NetworkMonitor.getInstance().stopMonitoring() }
        Log.i(TAG, "Peer closed")
    }

    /**
     * H.264 only, Constrained Baseline first (what the web client asks for at 720p: no CABAC, the
     * cheapest decode), then Main and High; plus their retransmission (rtx) entries. Only profiles
     * the device's decoder advertises, never a rewritten profile-level-id.
     */
    private fun videoCodecs(): List<org.webrtc.RtpCapabilities.CodecCapability> {
        val all = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        val h264 = all.filter { it.name.equals("H264", ignoreCase = true) }.sortedBy {
            when (it.parameters["profile-level-id"]?.take(2)?.lowercase()) {
                "42" -> 0
                "4d" -> 1
                "64" -> 2
                else -> 3
            }
        }
        if (h264.isEmpty()) error("VIDEO: this device has no H.264 decoder for WebRTC")
        val payloads = h264.map { it.preferredPayloadType.toString() }.toSet()
        val rtx = all.filter { it.name.equals("rtx", ignoreCase = true) && (it.parameters["apt"] ?: "") in payloads }
        return h264 + rtx
    }

    private fun answerVideoCodec(sdp: String): String {
        val video = sdp.replace("\r\n", "\n").split(Regex("(?m)(?=^m=)")).firstOrNull { it.startsWith("m=video") }
            ?: return "?"
        val lines = video.lines()
        val payload = lines.first().split(' ').getOrNull(3) ?: return "?"
        val name = lines.firstOrNull { it.startsWith("a=rtpmap:$payload ") }?.substringAfter(' ')?.substringBefore('/') ?: "?"
        val profile = lines.firstOrNull { it.startsWith("a=fmtp:$payload ") }
            ?.let { Regex("profile-level-id=([0-9a-fA-F]{6})").find(it)?.groupValues?.get(1) }
        val kind = when (profile?.take(2)?.lowercase()) {
            "42" -> " Baseline"
            "4d" -> " Main"
            "64" -> " High"
            else -> ""
        }
        return "$name$kind"
    }

    private suspend fun setDescription(stage: String, set: (SdpObserver) -> Unit) {
        val done = CompletableDeferred<Unit>()
        set(object : Sdp() {
            override fun onSetSuccess() {
                done.complete(Unit)
            }

            override fun onSetFailure(error: String?) {
                done.completeExceptionally(IllegalStateException("$stage: $error"))
            }
        })
        withTimeout(10_000) { done.await() }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            Log.i(TAG, "ICE: $state")
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "Transport: $state")
            if (state == PeerConnection.PeerConnectionState.CONNECTED) connected.complete(Unit)
            if (state == PeerConnection.PeerConnectionState.FAILED) {
                connected.completeExceptionally(IllegalStateException("TRANSPORT: connection failed"))
            }
            if (!closed.get()) events.onConnectionState(state)
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null || !candidate.sdp.startsWith("candidate:")) return
            synchronized(candidates) { candidates += candidate }
        }

        override fun onIceCandidatesRemoved(removed: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track() ?: return
            if (closed.get()) return
            track.setEnabled(true)
            when (track) {
                is VideoTrack -> events.onVideoTrack(track)
                is AudioTrack -> track.setVolume(1.0)
            }
        }
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private companion object {
        const val TAG = "Kiwi360-Xbox"
        const val OFFER_ATTEMPTS = 3
        const val OFFER_RETRY_MS = 400L
    }
}
