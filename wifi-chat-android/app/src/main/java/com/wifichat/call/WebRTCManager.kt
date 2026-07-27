package com.wifichat.call

import android.content.Context
import com.wifichat.data.FileLogger
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * WebRTC manager for voice and video calls over LAN.
 * No STUN/TURN servers needed — direct peer connection over WiFi.
 * Compatible with the web frontend's call.js WebRTC implementation.
 */
class WebRTCManager(private val context: Context) {

    private val TAG = "WebRTCManager"

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var localAudioTrack: AudioTrack? = null
    private var localVideoTrack: VideoTrack? = null
    private var localAudioSource: AudioSource? = null
    private var localVideoSource: VideoSource? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var eglBase: EglBase? = null
    private var localVideoSink: VideoSink? = null
    private var remoteVideoSink: VideoSink? = null

    var isMuted = false
        private set
    var isCameraOff = false
        private set

    // Callbacks
    var onIceCandidate: ((IceCandidate) -> Unit)? = null
    var onRemoteStream: ((MediaStream) -> Unit)? = null
    var onConnectionStateChange: ((PeerConnection.IceConnectionState) -> Unit)? = null
    var onLocalStream: ((MediaStream) -> Unit)? = null

    fun initialize() {
        eglBase = EglBase.create()

        val options = PeerConnectionFactory.InitializationOptions.builder(context)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)

        val audioDeviceModule = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase!!.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true))
            .createPeerConnectionFactory()

        FileLogger.i(TAG, "WebRTC initialized")
    }

    fun getEglBase(): EglBase? = eglBase

    fun setVideoSinks(local: VideoSink?, remote: VideoSink?) {
        localVideoSink = local
        remoteVideoSink = remote
    }

    /**
     * Set up local media (audio + optional video).
     */
    fun setupLocalMedia(isVideo: Boolean) {
        val factory = peerConnectionFactory ?: return

        // Audio
        val audioConstraints = MediaConstraints()
        localAudioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("audio0", localAudioSource)
        localAudioTrack?.setEnabled(true)

        // Video (if video call)
        if (isVideo) {
            localVideoSource = factory.createVideoSource(false)
            localVideoTrack = factory.createVideoTrack("video0", localVideoSource)
            localVideoTrack?.setEnabled(true)

            // Add local video sink
            localVideoSink?.let { localVideoTrack?.addSink(it) }

            // Start camera capture
            videoCapturer = createCameraCapturer()
            videoCapturer?.initialize(
                SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext),
                context,
                localVideoSource!!.capturerObserver
            )
            videoCapturer?.startCapture(640, 480, 30)
        }

        FileLogger.i(TAG, "Local media setup: audio=true, video=$isVideo")
    }

    private fun createCameraCapturer(): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(context)
        // Prefer front camera
        for (name in enumerator.deviceNames) {
            if (enumerator.isFrontFacing(name)) {
                return enumerator.createCapturer(name, null)
            }
        }
        // Fallback to any camera
        for (name in enumerator.deviceNames) {
            return enumerator.createCapturer(name, null)
        }
        FileLogger.w(TAG, "No camera found")
        return null
    }

    /**
     * Create PeerConnection — no ICE servers for LAN.
     */
    fun createPeerConnection() {
        val factory = peerConnectionFactory ?: return

        // No ICE servers needed for direct LAN connection
        val config = PeerConnection.RTCConfiguration(emptyList())
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN

        peerConnection = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                FileLogger.d(TAG, "ICE candidate: ${candidate.sdpMid}")
                onIceCandidate?.invoke(candidate)
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

            override fun onAddStream(stream: MediaStream) {
                FileLogger.i(TAG, "Remote stream added: ${stream.id}")
                // Attach remote video track to sink
                if (stream.videoTracks.isNotEmpty()) {
                    remoteVideoSink?.let { stream.videoTracks[0].addSink(it) }
                }
                onRemoteStream?.invoke(stream)
            }

            override fun onRemoveStream(stream: MediaStream) {
                FileLogger.i(TAG, "Remote stream removed")
            }

            override fun onDataChannel(dc: DataChannel) {}

            override fun onRenegotiationNeeded() {
                FileLogger.d(TAG, "Renegotiation needed")
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                FileLogger.i(TAG, "ICE connection state: $state")
                onConnectionStateChange?.invoke(state)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                FileLogger.i(TAG, "Connection state: $newState")
            }

            override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {}
            override fun onTrack(transceiver: RtpTransceiver) {
                FileLogger.d(TAG, "onTrack: ${transceiver.mediaType}")
            }
        }) ?: return

        // Add local tracks
        localAudioTrack?.let { track ->
            peerConnection?.addTrack(track, listOf("stream0"))
        }
        localVideoTrack?.let { track ->
            peerConnection?.addTrack(track, listOf("stream0"))
        }

        FileLogger.i(TAG, "PeerConnection created")
    }

    /**
     * Create SDP offer (caller side).
     */
    fun createOffer(callback: (SessionDescription) -> Unit) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }

        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                peerConnection?.setLocalDescription(SimpleSdpObserver(), sdp)
                callback(sdp)
                FileLogger.i(TAG, "Offer created")
            }
            override fun onCreateFailure(error: String) {
                FileLogger.e(TAG, "Create offer failed: $error")
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String) {}
        }, constraints)
    }

    /**
     * Set remote SDP and create answer (callee side).
     */
    fun createAnswer(remoteSdp: String, callback: (SessionDescription) -> Unit) {
        val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, remoteSdp)
        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
                }
                peerConnection?.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription) {
                        peerConnection?.setLocalDescription(SimpleSdpObserver(), sdp)
                        callback(sdp)
                        FileLogger.i(TAG, "Answer created")
                    }
                    override fun onCreateFailure(error: String) {
                        FileLogger.e(TAG, "Create answer failed: $error")
                    }
                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String) {}
                }, constraints)
            }
            override fun onSetFailure(error: String) {
                FileLogger.e(TAG, "Set remote description failed: $error")
            }
            override fun onCreateSuccess(sdp: SessionDescription) {}
            override fun onCreateFailure(error: String) {}
        }, remoteDesc)
    }

    /**
     * Set remote answer SDP (caller side after receiving answer).
     */
    fun setRemoteAnswer(sdp: String) {
        val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        peerConnection?.setRemoteDescription(SimpleSdpObserver(), remoteDesc)
        FileLogger.i(TAG, "Remote answer set")
    }

    /**
     * Add ICE candidate from remote peer.
     */
    fun addIceCandidate(sdpMid: String, sdpMLineIndex: Int, sdp: String) {
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, sdp)
        peerConnection?.addIceCandidate(candidate)
    }

    fun toggleMute(): Boolean {
        isMuted = !isMuted
        localAudioTrack?.setEnabled(!isMuted)
        return isMuted
    }

    fun toggleCamera(): Boolean {
        isCameraOff = !isCameraOff
        localVideoTrack?.setEnabled(!isCameraOff)
        return isCameraOff
    }

    fun cleanup() {
        try {
            videoCapturer?.stopCapture()
        } catch (e: Exception) {
            FileLogger.w(TAG, "Stop capture error", e)
        }
        videoCapturer?.dispose()
        videoCapturer = null

        localAudioTrack?.dispose()
        localVideoTrack?.dispose()
        localAudioSource?.dispose()
        localVideoSource?.dispose()
        localAudioTrack = null
        localVideoTrack = null
        localAudioSource = null
        localVideoSource = null

        peerConnection?.close()
        peerConnection?.dispose()
        peerConnection = null

        isMuted = false
        isCameraOff = false

        FileLogger.i(TAG, "WebRTC cleaned up")
    }

    fun destroy() {
        cleanup()
        peerConnectionFactory?.dispose()
        peerConnectionFactory = null
        eglBase?.release()
        eglBase = null
    }

    private class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) {
            FileLogger.e("SimpleSdpObserver", "Create failed: $error")
        }
        override fun onSetFailure(error: String) {
            FileLogger.e("SimpleSdpObserver", "Set failed: $error")
        }
    }
}
