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
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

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
    /** Fixed layout: indices `0..hostsCount-1` are hosts, `hostsCount..` are audiences. */
    private var connectionSlots: Array<RtcConnection?> = emptyArray()
    private var remoteVideoDisplayConnection: RtcConnection? = null
    private var hostUidAtIndex = IntArray(0)
    private var nextAudienceUid: Int = 0
    private var hostCycleAborted = false
    private var hostPublishingActive = BooleanArray(0)
    private val scheduledRunnables = mutableListOf<Runnable>()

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

    private data class PendingStringRejoin(
        val config: TestConfiguration,
        val hostIndex: Int,
        val onJoined: Runnable
    )

    private val stringRejoinQueue = ArrayDeque<PendingStringRejoin>()
    private var stringRejoinInFlight: PendingStringRejoin? = null

    private val engineEx: RtcEngineEx?
        get() = rtcEngine as? RtcEngineEx

    private val agoraHandler = object : IRtcEngineEventHandler() {
        override fun onError(err: Int) {
            post { appendLog("Agora error: $err") }
        }

        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            post {
                val inflight = stringRejoinInFlight
                if (inflight != null) {
                    stringRejoinInFlight = null
                    val idx = inflight.hostIndex
                    val account = inflight.config.stringAccountForHost(idx)
                    appendLog("didJoinChannel: $channel, account=$account, mappedUid=$uid (string accounts still get a numeric uid from the SDK)")
                    if (idx < connectionSlots.size) {
                        connectionSlots[idx] = RtcConnection().apply {
                            channelId = channel ?: ""
                            localUid = uid
                        }
                    }
                    val cfg = inflight.config
                    if (cfg.publishCamera &&
                        !usesReplicateCustomVideo(cfg) &&
                        idx == 0
                    ) {
                        rtcEngine?.startPreview()
                    }
                    inflight.onJoined.run()
                    drainStringRejoinQueue()
                    return@post
                }
                if (awaitingStringUidFinalization && connectionSlots.isNotEmpty()) {
                    val idx = stringUidJoinOrder.pollFirst() ?: return@post
                    val cfg = lastConfigForJoin
                    val account = when {
                        cfg == null -> "?"
                        idx < cfg.hostsCount -> cfg.stringAccountForHost(idx)
                        else -> cfg.stringAccountForAudience(idx - cfg.hostsCount)
                    }
                    appendLog("didJoinChannel: $channel, account=$account, mappedUid=$uid (string accounts still get a numeric uid from the SDK)")
                    if (idx < connectionSlots.size) {
                        connectionSlots[idx] = RtcConnection().apply {
                            channelId = channel ?: ""
                            localUid = uid
                        }
                        cfg?.let { tryFinalizeStringUidConnections(it) }
                    }
                } else if (!awaitingStringUidFinalization) {
                    appendLog("didJoinChannel: $channel, localUid=$uid (numeric join)")
                }
            }
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            post { appendLog("Remote user joined: uid=$uid (SDK always reports numeric UIDs)") }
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

    private fun usesReplicateCustomVideo(config: TestConfiguration): Boolean =
        config.publishCamera &&
            config.hostsCount >= 1 &&
            config.replicateCameraToAllHostsViaCustomVideo &&
            sharedCustomVideoTrackIds.size == config.hostsCount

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
            if (configuration.publishCamera && configuration.hostsCount > 0) {
                if (configuration.replicateCameraToAllHostsViaCustomVideo) {
                    appendLog("Video: one camera feed is replicated to each host via custom video tracks.")
                } else if (configuration.hostsCount > 2) {
                    appendLog("Video: at most two SDK camera streams (primary + secondary). Hosts 3+ are audio-only.")
                }
            }

            hostCycleAborted = false
            scheduledRunnables.clear()
            hostPublishingActive = BooleanArray(configuration.hostsCount) { true }
            hostUidAtIndex = IntArray(configuration.hostsCount)

            configureEngine(configuration)
            runJoinSequence(configuration)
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
        hostCycleAborted = true
        scheduledRunnables.forEach { mainHandler.removeCallbacks(it) }
        scheduledRunnables.clear()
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
        stringRejoinQueue.clear()
        stringRejoinInFlight = null
        sharedCameraVideoPusher?.stop()
        sharedCameraVideoPusher = null
        for (vid in sharedCustomVideoTrackIds) {
            engine.destroyCustomVideoTrack(vid)
        }
        sharedCustomVideoTrackIds.clear()
        useSecondaryCameraForSecondHost = false
        engine.stopPreview()
        for (i in connectionSlots.indices.reversed()) {
            connectionSlots[i]?.let { engineEx?.leaveChannelEx(it) }
        }
        connectionSlots = emptyArray()
        remoteVideoDisplayConnection = null
        updateState {
            it.copy(
                remoteVideoUids = emptyList(),
                videoBindingEpoch = 0
            )
        }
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
            mAreaCode = GeoMappings.rtcAreaCodeMask(config.parsedGeoRegionKeys())
        }
        rtcEngine = RtcEngine.create(cfg) as RtcEngineEx
        val engine = rtcEngine ?: return

        val needsVideo = config.publishCamera && config.hostsCount > 0
        val replicateCustomVideo =
            config.publishCamera && config.hostsCount >= 1 && config.replicateCameraToAllHostsViaCustomVideo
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

    private fun runJoinSequence(config: TestConfiguration) {
        val engine = engineEx ?: return
        if (config.publishAudio && config.useSyntheticAudio && syntheticAudioTrackIds.size != config.hostsCount) {
            return
        }
        if (config.publishCamera && config.replicateCameraToAllHostsViaCustomVideo &&
            sharedCustomVideoTrackIds.size != config.hostsCount
        ) {
            appendLog("joinChannelEx skipped: custom video track count does not match host count.")
            return
        }

        lastConfigForJoin = config
        val audienceGapMs = if (config.useStringUid) {
            if (config.audienceJoinIntervalSec > 0) {
                appendLog("Audience join interval ignored with string UID (all clients join at once).")
            }
            0L
        } else {
            (config.audienceJoinIntervalSec * 1000).toLong().coerceAtLeast(0)
        }

        val geoKeys = config.parsedGeoRegionKeys()
        if (geoKeys.isNotEmpty()) {
            appendLog(
                "Geofence: applying union of ${geoKeys.size} region(s) at engine init " +
                    "(web can round-robin per audience; native uses one engine)."
            )
        }

        if (config.useStringUid) {
            awaitingStringUidFinalization = true
            stringUidJoinOrder.clear()
            val total = config.hostsCount + config.audiencesCount
            for (i in 0 until total) stringUidJoinOrder.add(i)
            joinWithStringAccounts(config, engine)
            return
        }

        awaitingStringUidFinalization = false
        if (config.audiencesCount > 0 && audienceGapMs > 0) {
            joinNumericHostsOnly(config, engine)
            startHostCycleLoopsIfNeeded(config)
            scheduleAudienceJoin(config, engine, 0, audienceGapMs)
        } else {
            joinWithNumericUidsSync(config, engine)
            startHostCycleLoopsIfNeeded(config)
            remoteVideoDisplayConnection = pickConnectionForRemoteVideoDisplay(config)
            markRemoteVideoBindingsReady()
        }
    }

    private fun joinNumericHostsOnly(config: TestConfiguration, engine: RtcEngineEx) {
        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        var nextUid = if (config.uidStart == 0) 100_000 else config.uidStart

        connectionSlots = arrayOfNulls(config.hostsCount + config.audiencesCount)
        for (hostIndex in 0 until config.hostsCount) {
            val connection = RtcConnection().apply {
                channelId = channel
                localUid = nextUid
            }
            hostUidAtIndex[hostIndex] = nextUid
            nextUid += 1

            val options = buildHostMediaOptions(config, hostIndex)
            val code = engine.joinChannelEx(token, connection, options, agoraHandler)
            if (code != 0) {
                appendLog("joinChannelEx (host $hostIndex) failed: $code")
            } else {
                connectionSlots[hostIndex] = connection
            }
        }
        nextAudienceUid = nextUid
    }

    private fun scheduleAudienceJoin(
        config: TestConfiguration,
        engine: RtcEngineEx,
        audienceIndex: Int,
        gapMs: Long
    ) {
        val r = Runnable {
            if (hostCycleAborted) return@Runnable
            joinOneNumericAudience(config, engine, audienceIndex)
            if (audienceIndex < config.audiencesCount - 1) {
                val next = Runnable {
                    scheduleAudienceJoin(config, engine, audienceIndex + 1, gapMs)
                }
                scheduledRunnables.add(next)
                mainHandler.postDelayed(next, gapMs)
            } else {
                remoteVideoDisplayConnection = pickConnectionForRemoteVideoDisplay(config)
                markRemoteVideoBindingsReady()
            }
        }
        scheduledRunnables.add(r)
        mainHandler.post(r)
    }

    private fun joinOneNumericAudience(config: TestConfiguration, engine: RtcEngineEx, audienceIndex: Int) {
        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        val connection = RtcConnection().apply {
            channelId = channel
            localUid = nextAudienceUid
        }
        nextAudienceUid += 1
        val options = buildAudienceMediaOptions(config)
        val code = engine.joinChannelEx(token, connection, options, agoraHandler)
        if (code != 0) {
            appendLog("joinChannelEx (audience $audienceIndex) failed: $code")
        } else {
            connectionSlots[config.hostsCount + audienceIndex] = connection
        }
    }

    private fun joinWithNumericUidsSync(config: TestConfiguration, engine: RtcEngineEx) {
        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        var nextUid = if (config.uidStart == 0) 100_000 else config.uidStart

        connectionSlots = arrayOfNulls(config.hostsCount + config.audiencesCount)
        for (hostIndex in 0 until config.hostsCount) {
            val connection = RtcConnection().apply {
                channelId = channel
                localUid = nextUid
            }
            hostUidAtIndex[hostIndex] = nextUid
            nextUid += 1

            val options = buildHostMediaOptions(config, hostIndex)
            val code = engine.joinChannelEx(token, connection, options, agoraHandler)
            if (code != 0) {
                appendLog("joinChannelEx (host $hostIndex) failed: $code")
            } else {
                connectionSlots[hostIndex] = connection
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
                connectionSlots[config.hostsCount + audienceIndex] = connection
            }
        }
    }

    private fun joinWithStringAccounts(config: TestConfiguration, engine: RtcEngineEx) {
        val total = config.hostsCount + config.audiencesCount
        if (total <= 0) return

        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        val appId = config.appId.trim()

        connectionSlots = arrayOfNulls(total)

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
        if (connectionSlots.isEmpty() || connectionSlots.any { it == null }) return
        awaitingStringUidFinalization = false
        remoteVideoDisplayConnection = pickConnectionForRemoteVideoDisplay(config)
        startHostCycleLoopsIfNeeded(config)
        markRemoteVideoBindingsReady()
    }

    private fun startHostCycleLoopsIfNeeded(config: TestConfiguration) {
        if (!config.hostCyclingEnabled() || hostCycleAborted) return
        appendLog(
            "Host cycling: stagger ${config.hostStaggerOffsetSec}s, " +
                "publish min ${config.hostPublishDurationSec}s, rejoin gap min ${config.hostRejoinIntervalSec}s"
        )
        for (hostIndex in 0 until config.hostsCount) {
            val staggerMs = (config.hostStaggerOffsetSec * 1000 * hostIndex).toLong().coerceAtLeast(0)
            val r = Runnable {
                if (hostCycleAborted) return@Runnable
                runHostCycleLoop(config, hostIndex)
            }
            scheduledRunnables.add(r)
            mainHandler.postDelayed(r, staggerMs)
        }
    }

    private fun runHostCycleLoop(config: TestConfiguration, hostIndex: Int) {
        val firstPublishMs = cyclePublishMs(config)
        val r = Runnable {
            if (hostCycleAborted) return@Runnable
            hostCycleLeaveRejoinAndRepeat(config, hostIndex)
        }
        scheduledRunnables.add(r)
        mainHandler.postDelayed(r, firstPublishMs)
    }

    private fun hostCycleLeaveRejoinAndRepeat(config: TestConfiguration, hostIndex: Int) {
        if (hostCycleAborted) return
        val engine = engineEx ?: return
        val conn = connectionSlots.getOrNull(hostIndex) ?: return
        hostPublishingActive[hostIndex] = false
        engine.leaveChannelEx(conn)
        connectionSlots[hostIndex] = null
        appendLog("Host $hostIndex left channel (cycling)")

        val rejoinMs = cycleRejoinMs(config)
        val rAfterGap = Runnable rAfterGap@{
            if (hostCycleAborted) return@rAfterGap
            if (config.useStringUid) {
                enqueueStringHostRejoinForCycle(config, hostIndex)
            } else {
                rejoinHostAtIndex(config, hostIndex)
                hostPublishingActive[hostIndex] = true
                val publishMs = cyclePublishMs(config)
                val rNext = Runnable rNext@{
                    if (hostCycleAborted) return@rNext
                    hostCycleLeaveRejoinAndRepeat(config, hostIndex)
                }
                scheduledRunnables.add(rNext)
                mainHandler.postDelayed(rNext, publishMs)
            }
        }
        scheduledRunnables.add(rAfterGap)
        mainHandler.postDelayed(rAfterGap, rejoinMs)
    }

    private fun enqueueStringHostRejoinForCycle(config: TestConfiguration, hostIndex: Int) {
        val publishMsRunnable = Runnable publishMsRunnable@{
            if (hostCycleAborted) return@publishMsRunnable
            hostPublishingActive[hostIndex] = true
            val publishMs = cyclePublishMs(config)
            val rNext = Runnable rNextCycle@{
                if (hostCycleAborted) return@rNextCycle
                hostCycleLeaveRejoinAndRepeat(config, hostIndex)
            }
            scheduledRunnables.add(rNext)
            mainHandler.postDelayed(rNext, publishMs)
        }
        stringRejoinQueue.addLast(PendingStringRejoin(config, hostIndex, publishMsRunnable))
        drainStringRejoinQueue()
    }

    private fun drainStringRejoinQueue() {
        if (stringRejoinInFlight != null) return
        val pending = stringRejoinQueue.removeFirstOrNull() ?: return
        stringRejoinInFlight = pending
        executeStringRejoin(pending)
    }

    private fun executeStringRejoin(pending: PendingStringRejoin) {
        val engine = engineEx ?: run {
            stringRejoinInFlight = null
            drainStringRejoinQueue()
            return
        }
        val config = pending.config
        val hostIndex = pending.hostIndex
        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        val appId = config.appId.trim()
        val account = config.stringAccountForHost(hostIndex)
        engine.registerLocalUserAccount(appId, account)
        val options = buildHostMediaOptions(config, hostIndex)
        val code = engine.joinChannelWithUserAccountEx(token, channel, account, options, agoraHandler)
        if (code != 0) {
            appendLog("Host $hostIndex string rejoin failed: $code")
            stringRejoinInFlight = null
            drainStringRejoinQueue()
        }
    }

    private fun rejoinHostAtIndex(config: TestConfiguration, hostIndex: Int) {
        val engine = engineEx ?: return
        val token = config.token.trim().ifEmpty { null }
        val channel = config.channelName.trim()
        val uid = hostUidAtIndex.getOrNull(hostIndex) ?: return
        val connection = RtcConnection().apply {
            channelId = channel
            localUid = uid
        }
        val options = buildHostMediaOptions(config, hostIndex)
        val code = engine.joinChannelEx(token, connection, options, agoraHandler)
        if (code != 0) {
            appendLog("Host $hostIndex rejoin failed: $code")
            return
        }
        connectionSlots[hostIndex] = connection
        appendLog("Host $hostIndex rejoined channel (cycling)")
        if (config.publishCamera && !usesReplicateCustomVideo(config) && hostIndex == 0) {
            engine.startPreview()
        }
    }

    private fun cyclePublishMs(config: TestConfiguration): Long {
        val minS = config.hostPublishDurationSec.coerceAtLeast(0.0)
        if (config.hostRandomTiming && config.hostPublishMaxSec > minS) {
            val ms = Random.nextDouble(minS, config.hostPublishMaxSec) * 1000.0
            return max(1L, ms.toLong())
        }
        val raw = (minS * 1000).toLong()
        return if (raw <= 0L) 1L else raw
    }

    private fun cycleRejoinMs(config: TestConfiguration): Long {
        val minS = config.hostRejoinIntervalSec.coerceAtLeast(0.0)
        if (config.hostRandomTiming && config.hostRejoinMaxSec > minS) {
            val ms = Random.nextDouble(minS, config.hostRejoinMaxSec) * 1000.0
            return max(0L, ms.toLong())
        }
        return (minS * 1000).toLong().coerceAtLeast(0L)
    }

    private fun markRemoteVideoBindingsReady() {
        updateState { it.copy(videoBindingEpoch = it.videoBindingEpoch + 1) }
    }

    private fun buildHostMediaOptions(config: TestConfiguration, hostIndex: Int): ChannelMediaOptions {
        val replicateCustomVideo = usesReplicateCustomVideo(config)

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
        if (connectionSlots.isEmpty()) return null
        if (config.audiencesCount > 0) {
            val firstAudienceIndex = config.hostsCount
            if (firstAudienceIndex < connectionSlots.size) {
                return connectionSlots[firstAudienceIndex]
            }
        }
        return connectionSlots.firstOrNull { it != null }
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
            configuration.hostsCount < 1 ||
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
            if (idx < hostPublishingActive.size && !hostPublishingActive[idx]) return@forEachIndexed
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
