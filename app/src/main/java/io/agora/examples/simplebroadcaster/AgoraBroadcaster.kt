package io.agora.examples.simplebroadcaster

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcConnection
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import io.agora.rtc2.RtcEngineEx
import io.agora.rtc2.audio.AudioTrackConfig
import io.agora.rtc2.video.VideoCanvas
import io.agora.rtc2.video.VideoEncoderConfiguration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sin

data class BroadcasterUiState(
    val isRunning: Boolean = false,
    val isStarting: Boolean = false,
    val timeRemaining: Int = 0,
    val statusText: String = "Test Stopped",
    val logs: List<String> = emptyList(),
    val remoteVideoUids: List<Int> = emptyList(),
    val videoBindingEpoch: Int = 0
)

/**
 * Kotlin port of the iOS [AgoraManager]: one [RtcEngine] and multiple [RtcEngineEx.joinChannelEx] connections
 * (same channel, unique local UIDs).
 */
class AgoraBroadcaster(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rtcEngine: RtcEngine? = null
    private val _uiState = MutableStateFlow(BroadcasterUiState())
    val uiState: StateFlow<BroadcasterUiState> = _uiState.asStateFlow()

    private var countdownTimer: Runnable? = null
    private var toneTimer: Runnable? = null
    private val activeConnections = mutableListOf<RtcConnection>()
    private var remoteVideoDisplayConnection: RtcConnection? = null
    private var pendingConnectionSlots: Array<RtcConnection?> = emptyArray()

    private val syntheticAudioTrackIds = mutableListOf<Int>()
    private val tonePhases = mutableListOf<Double>()
    private val toneSampleRate = 48_000
    private val toneSamplesPerTick = 480

    private var useSecondaryCameraForSecondHost = false
    private val sharedCustomVideoTrackIds = mutableListOf<Int>()
    private var sharedCameraVideoPusher: SharedCameraVideoPusher? = null

    private var lastConfigForJoin: TestConfiguration? = null
    private var awaitingStringUidFinalization = false
    private val stringUidJoinOrder = java.util.ArrayDeque<Int>()

    private val engineEx: RtcEngineEx?
        get() = rtcEngine as? RtcEngineEx

    private val agoraHandler = object : IRtcEngineEventHandler() {
        override fun onError(err: Int) {
            post { appendLog("Agora error: $err") }
        }

        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            post {
                appendLog("didJoinChannel: $channel, uid: $uid")
                if (awaitingStringUidFinalization && pendingConnectionSlots.isNotEmpty()) {
                    val idx = stringUidJoinOrder.pollFirst() ?: return@post
                    if (idx < pendingConnectionSlots.size) {
                        pendingConnectionSlots[idx] = RtcConnection().apply {
                            channelId = channel ?: ""
                            localUid = uid
                        }
                        lastConfigForJoin?.let { tryFinalizeStringUidConnections(it) }
                    }
                }
            }
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            post { appendLog("Remote user joined: $uid") }
        }

        override fun onUserOffline(uid: Int, reason: Int) {
            post {
                appendLog("Remote user left: $uid, reason: $reason")
                updateRemoteUids { it.filter { u -> u != uid } }
            }
        }

        override fun onRemoteVideoStateChanged(uid: Int, state: Int, reason: Int, elapsed: Int) {
            post {
                when (state) {
                    Constants.REMOTE_VIDEO_STATE_DECODING -> {
                        updateRemoteUids { if (it.contains(uid)) it else it + uid }
                    }
                    Constants.REMOTE_VIDEO_STATE_STOPPED,
                    Constants.REMOTE_VIDEO_STATE_FAILED -> {
                        updateRemoteUids { it.filter { u -> u != uid } }
                    }
                }
            }
        }

        override fun onTokenPrivilegeWillExpire(token: String?) {
            post { appendLog("Token will expire soon. Fetch and renew token.") }
        }
    }

    private fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun updateState(reducer: (BroadcasterUiState) -> BroadcasterUiState) {
        _uiState.value = reducer(_uiState.value)
    }

    private fun updateRemoteUids(reducer: (List<Int>) -> List<Int>) {
        updateState { it.copy(remoteVideoUids = reducer(it.remoteVideoUids)) }
    }

    private fun appendLog(message: String) {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val line = "[${fmt.format(Date())}] $message"
        updateState { it.copy(logs = it.logs + line) }
    }

    fun startTest(configuration: TestConfiguration) {
        if (_uiState.value.isRunning) {
            appendLog("Test is already running")
            return
        }
        if (_uiState.value.isStarting) return
        if (configuration.appId.trim().isEmpty()) {
            appendLog("Please enter an App ID")
            return
        }
        if (configuration.totalConnections <= 0) {
            appendLog("Configure at least one host or audience")
            return
        }

        updateState { it.copy(isStarting = true, statusText = "Starting…") }
        try {
            if (configuration.publishCamera && configuration.hostsCount > 2) {
                if (configuration.replicateCameraToAllHostsViaCustomVideo) {
                    appendLog("Video: one camera feed is replicated to each host via custom video tracks.")
                } else {
                    appendLog("Video: at most two SDK camera streams (primary + secondary). Hosts 3+ are audio-only.")
                }
            }

            configureEngine(configuration)
            joinAllConnections(configuration)
            startSharedCameraVideoIfNeeded(configuration)
            startSyntheticTonePumpIfNeeded(configuration)
            beginCountdownTimer(configuration.testDurationSeconds)

            updateState {
                it.copy(
                    isRunning = true,
                    isStarting = false,
                    statusText = "Test Running"
                )
            }
            appendLog(
                "Started test: ${configuration.hostsCount} host(s), " +
                    "${configuration.audiencesCount} audience(s) in channel ${configuration.channelName}"
            )
        } catch (e: Exception) {
            appendLog("Start failed: ${e.message}")
            teardownEngine()
            updateState {
                it.copy(
                    isRunning = false,
                    isStarting = false,
                    statusText = "Test Stopped"
                )
            }
        }
    }

    fun stopTest() {
        countdownTimer?.let { mainHandler.removeCallbacks(it) }
        countdownTimer = null
        toneTimer?.let { mainHandler.removeCallbacks(it) }
        toneTimer = null
        teardownEngine()
        updateState {
            BroadcasterUiState(
                isRunning = false,
                timeRemaining = 0,
                statusText = "Test Stopped",
                logs = it.logs
            )
        }
        appendLog("Stopped test")
    }

    private fun teardownEngine() {
        val engine = rtcEngine ?: return
        sharedCameraVideoPusher?.stop()
        sharedCameraVideoPusher = null
        for (vid in sharedCustomVideoTrackIds) {
            engine.destroyCustomVideoTrack(vid)
        }
        sharedCustomVideoTrackIds.clear()
        useSecondaryCameraForSecondHost = false
        engine.stopPreview()
        for (connection in activeConnections.asReversed()) {
            engineEx?.leaveChannelEx(connection)
        }
        activeConnections.clear()
        remoteVideoDisplayConnection = null
        updateState {
            it.copy(
                remoteVideoUids = emptyList(),
                videoBindingEpoch = 0
            )
        }
        pendingConnectionSlots = emptyArray()
        for (tid in syntheticAudioTrackIds) {
            engine.destroyCustomAudioTrack(tid)
        }
        syntheticAudioTrackIds.clear()
        tonePhases.clear()
        RtcEngine.destroy()
        rtcEngine = null
    }

    private fun configureEngine(config: TestConfiguration) {
        teardownEngine()

        val cfg = RtcEngineConfig().apply {
            mContext = appContext.applicationContext
            mAppId = config.appId.trim()
            mEventHandler = agoraHandler
        }
        rtcEngine = RtcEngine.create(cfg) as RtcEngineEx
        val engine = rtcEngine ?: return

        val needsVideo = config.publishCamera && config.hostsCount > 0
        val replicateCustomVideo =
            config.publishCamera && config.hostsCount >= 2 && config.replicateCameraToAllHostsViaCustomVideo
        useSecondaryCameraForSecondHost = false
        sharedCustomVideoTrackIds.clear()

        if (needsVideo) {
            engine.enableVideo()
            val vc = VideoEncoderConfiguration().apply {
                dimensions = VideoEncoderConfiguration.VideoDimensions(
                    config.videoResolution.width,
                    config.videoResolution.height
                )
                frameRate = config.videoFrameRate.fps
                bitrate = VideoEncoderConfiguration.STANDARD_BITRATE
                orientationMode = VideoEncoderConfiguration.ORIENTATION_MODE.ORIENTATION_MODE_ADAPTIVE
                mirrorMode = VideoEncoderConfiguration.MIRROR_MODE_TYPE.MIRROR_MODE_AUTO
            }
            engine.setVideoEncoderConfiguration(vc)

            if (replicateCustomVideo) {
                repeat(config.hostsCount) { hostIndex ->
                    val vid = engine.createCustomVideoTrack()
                    if (vid < 0) {
                        appendLog("createCustomVideoTrack failed for host $hostIndex.")
                    } else {
                        sharedCustomVideoTrackIds.add(vid)
                    }
                }
                if (sharedCustomVideoTrackIds.size != config.hostsCount) {
                    appendLog("Aborting: could not create one custom video track per host.")
                } else {
                    appendLog(
                        "Custom video: one camera feed will be pushed to ${sharedCustomVideoTrackIds.size} track(s)."
                    )
                }
            } else {
                engine.startPreview()
            }
        } else {
            engine.disableVideo()
        }

        engine.enableAudio()
        engine.setAudioScenario(config.audioScenario.toAgoraScenario())
        engine.setAudioProfile(config.audioProfile.toAgoraProfile())

        if (config.publishAudio && config.useSyntheticAudio && config.hostsCount > 0) {
            repeat(config.hostsCount) { hostIndex ->
                val trackCfg = AudioTrackConfig().apply {
                    enableLocalPlayback = false
                    enableAudioProcessing = false
                }
                val tid = engine.createCustomAudioTrack(Constants.AudioTrackType.AUDIO_TRACK_DIRECT, trackCfg)
                if (tid < 0) {
                    appendLog("createCustomAudioTrack failed for host $hostIndex (code $tid)")
                } else {
                    syntheticAudioTrackIds.add(tid)
                    tonePhases.add(0.0)
                }
            }
            if (syntheticAudioTrackIds.size != config.hostsCount) {
                appendLog("Aborting: not all synthetic audio tracks could be created.")
            }
        }
    }

    private fun joinAllConnections(config: TestConfiguration) {
        val engine = engineEx ?: return
        if (config.publishAudio && config.useSyntheticAudio && syntheticAudioTrackIds.size != config.hostsCount) {
            return
        }
        if (config.publishCamera && config.hostsCount >= 2 &&
            config.replicateCameraToAllHostsViaCustomVideo &&
            sharedCustomVideoTrackIds.size != config.hostsCount
        ) {
            appendLog("joinChannelEx skipped: custom video track count does not match host count.")
            return
        }

        pendingConnectionSlots = emptyArray()
        lastConfigForJoin = config

        if (config.useStringUid) {
            awaitingStringUidFinalization = true
            stringUidJoinOrder.clear()
            val total = config.hostsCount + config.audiencesCount
            for (i in 0 until total) stringUidJoinOrder.add(i)
            joinWithStringAccounts(config, engine)
        } else {
            awaitingStringUidFinalization = false
            joinWithNumericUids(config, engine)
        }
    }

    private fun joinWithNumericUids(config: TestConfiguration, engine: RtcEngineEx) {
        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        var nextUid = if (config.uidStart == 0) 100_000 else config.uidStart

        for (hostIndex in 0 until config.hostsCount) {
            val connection = RtcConnection().apply {
                channelId = channel
                localUid = nextUid
            }
            nextUid += 1

            val options = buildHostMediaOptions(config, hostIndex)
            val code = engine.joinChannelEx(token, connection, options, agoraHandler)
            if (code != 0) {
                appendLog("joinChannelEx (host $hostIndex) failed: $code")
            } else {
                activeConnections.add(connection)
            }
        }

        for (audienceIndex in 0 until config.audiencesCount) {
            val connection = RtcConnection().apply {
                channelId = channel
                localUid = nextUid
            }
            nextUid += 1

            val options = buildAudienceMediaOptions(config)
            val code = engine.joinChannelEx(token, connection, options, agoraHandler)
            if (code != 0) {
                appendLog("joinChannelEx (audience $audienceIndex) failed: $code")
            } else {
                activeConnections.add(connection)
            }
        }

        remoteVideoDisplayConnection = pickConnectionForRemoteVideoDisplay(config)
        markRemoteVideoBindingsReady()
    }

    private fun joinWithStringAccounts(config: TestConfiguration, engine: RtcEngineEx) {
        val total = config.hostsCount + config.audiencesCount
        if (total <= 0) return

        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        val appId = config.appId.trim()

        pendingConnectionSlots = Array(total) { null }

        for (hostIndex in 0 until config.hostsCount) {
            val account = config.stringAccountForHost(hostIndex)
            engine.registerLocalUserAccount(appId, account)

            val options = buildHostMediaOptions(config, hostIndex)
            val code = engine.joinChannelWithUserAccountEx(token, channel, account, options, agoraHandler)
            if (code != 0) {
                appendLog("joinChannelWithUserAccountEx (host $hostIndex, account $account) failed: $code")
            }
        }

        for (audienceIndex in 0 until config.audiencesCount) {
            val account = config.stringAccountForAudience(audienceIndex)
            engine.registerLocalUserAccount(appId, account)

            val options = buildAudienceMediaOptions(config)
            val code = engine.joinChannelWithUserAccountEx(token, channel, account, options, agoraHandler)
            if (code != 0) {
                appendLog("joinChannelWithUserAccountEx (audience $audienceIndex, account $account) failed: $code")
            }
        }
    }

    private fun tryFinalizeStringUidConnections(config: TestConfiguration) {
        if (pendingConnectionSlots.isEmpty() || pendingConnectionSlots.any { it == null }) return
        activeConnections.clear()
        activeConnections.addAll(pendingConnectionSlots.filterNotNull())
        pendingConnectionSlots = emptyArray()
        remoteVideoDisplayConnection = pickConnectionForRemoteVideoDisplay(config)
        markRemoteVideoBindingsReady()
    }

    private fun markRemoteVideoBindingsReady() {
        updateState { it.copy(videoBindingEpoch = it.videoBindingEpoch + 1) }
    }

    private fun buildHostMediaOptions(config: TestConfiguration, hostIndex: Int): ChannelMediaOptions {
        val replicateCustomVideo =
            config.publishCamera && config.hostsCount >= 2 &&
                config.replicateCameraToAllHostsViaCustomVideo &&
                sharedCustomVideoTrackIds.size == config.hostsCount

        return ChannelMediaOptions().apply {
            channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
            clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
            if (config.publishCamera) {
                if (replicateCustomVideo) {
                    publishCameraTrack = false
                    publishSecondaryCameraTrack = false
                    publishCustomVideoTrack = true
                    customVideoTrackId = sharedCustomVideoTrackIds[hostIndex]
                } else {
                    publishCustomVideoTrack = false
                    when (hostIndex) {
                        0 -> {
                            publishCameraTrack = true
                            publishSecondaryCameraTrack = false
                        }
                        1 -> {
                            publishCameraTrack = false
                            publishSecondaryCameraTrack = useSecondaryCameraForSecondHost
                        }
                        else -> {
                            publishCameraTrack = false
                            publishSecondaryCameraTrack = false
                        }
                    }
                }
            } else {
                publishCameraTrack = false
                publishSecondaryCameraTrack = false
                publishCustomVideoTrack = false
            }
            autoSubscribeAudio = true
            autoSubscribeVideo = true
            audienceLatencyLevel = config.audienceType.audienceLatencyLevel()

            if (config.publishAudio) {
                if (config.useSyntheticAudio) {
                    publishMicrophoneTrack = false
                    publishCustomAudioTrack = true
                    publishCustomAudioTrackId = syntheticAudioTrackIds[hostIndex]
                } else {
                    publishMicrophoneTrack = true
                    publishCustomAudioTrack = false
                }
            } else {
                publishMicrophoneTrack = false
                publishCustomAudioTrack = false
            }
        }
    }

    private fun buildAudienceMediaOptions(config: TestConfiguration): ChannelMediaOptions =
        ChannelMediaOptions().apply {
            channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
            clientRoleType = Constants.CLIENT_ROLE_AUDIENCE
            publishMicrophoneTrack = false
            publishCameraTrack = false
            autoSubscribeAudio = true
            autoSubscribeVideo = true
            audienceLatencyLevel = config.audienceType.audienceLatencyLevel()
        }

    private fun pickConnectionForRemoteVideoDisplay(config: TestConfiguration): RtcConnection? {
        if (activeConnections.isEmpty()) return null
        if (config.audiencesCount > 0) {
            val firstAudienceIndex = config.hostsCount
            if (firstAudienceIndex < activeConnections.size) {
                return activeConnections[firstAudienceIndex]
            }
        }
        return activeConnections.firstOrNull()
    }

    fun setupRemoteVideo(uid: Int, view: SurfaceView) {
        val engine = engineEx ?: return
        val connection = remoteVideoDisplayConnection ?: return
        val canvas = VideoCanvas(view, Constants.RENDER_MODE_FIT, uid)
        engine.setupRemoteVideoEx(canvas, connection)
    }

    fun removeRemoteVideo(uid: Int, view: SurfaceView) {
        val engine = engineEx ?: return
        val connection = remoteVideoDisplayConnection ?: return
        val canvas = VideoCanvas(view, Constants.RENDER_MODE_FIT, uid)
        canvas.view = null
        engine.setupRemoteVideoEx(canvas, connection)
    }

    private fun startSharedCameraVideoIfNeeded(configuration: TestConfiguration) {
        val engine = rtcEngine ?: return
        if (!configuration.publishCamera ||
            configuration.hostsCount < 2 ||
            !configuration.replicateCameraToAllHostsViaCustomVideo ||
            sharedCustomVideoTrackIds.size != configuration.hostsCount
        ) {
            return
        }
        val pusher = SharedCameraVideoPusher(engine, sharedCustomVideoTrackIds.toIntArray())
        pusher.start(appContext, configuration.videoResolution.longestEdge) { msg ->
            appendLog("Shared camera: $msg")
        }
        sharedCameraVideoPusher = pusher
    }

    private fun startSyntheticTonePumpIfNeeded(configuration: TestConfiguration) {
        if (!configuration.publishAudio ||
            !configuration.useSyntheticAudio ||
            syntheticAudioTrackIds.isEmpty() ||
            rtcEngine == null
        ) {
            return
        }
        val engine = rtcEngine ?: return
        val intervalMs = (toneSamplesPerTick * 1000L) / toneSampleRate
        val tick = object : Runnable {
            override fun run() {
                pushSyntheticToneFrames(engine)
                toneTimer?.let { mainHandler.postDelayed(it, intervalMs) }
            }
        }
        toneTimer = tick
        mainHandler.post(tick)
        appendLog(
            "Synthetic tone pump: $toneSampleRate Hz, $toneSamplesPerTick samples/tick, " +
                "${syntheticAudioTrackIds.size} track(s)."
        )
    }

    private fun pushSyntheticToneFrames(engine: RtcEngine) {
        val samples = toneSamplesPerTick
        val amplitude = 0.15 * Short.MAX_VALUE.toDouble()

        syntheticAudioTrackIds.forEachIndexed { idx, trackId ->
            if (idx >= tonePhases.size) return@forEachIndexed
            val frequency = 440.0 + (idx % 24) * 20.0
            var phase = tonePhases[idx]
            val buffer = ByteBuffer.allocateDirect(samples * 2)
            val shortBuf = buffer.asShortBuffer()
            for (i in 0 until samples) {
                val s = sin(phase) * amplitude
                shortBuf.put(s.toInt().toShort())
                phase += 2.0 * kotlin.math.PI * frequency / toneSampleRate
            }
            tonePhases[idx] = phase
            val ts = System.currentTimeMillis()
            buffer.rewind()
            engine.pushExternalAudioFrame(
                buffer,
                ts,
                toneSampleRate,
                1,
                Constants.BytesPerSample.TWO_BYTES_PER_SAMPLE,
                trackId
            )
        }
    }

    private fun beginCountdownTimer(durationSeconds: Int) {
        updateState { it.copy(timeRemaining = maxOf(0, durationSeconds)) }
        val runnable = object : Runnable {
            override fun run() {
                val cur = _uiState.value.timeRemaining
                if (cur <= 0) {
                    appendLog("Test duration completed")
                    stopTest()
                    return
                }
                updateState { it.copy(timeRemaining = cur - 1) }
                countdownTimer?.let { mainHandler.postDelayed(it, 1000L) }
            }
        }
        countdownTimer = runnable
        mainHandler.postDelayed(runnable, 1000L)
    }
}
