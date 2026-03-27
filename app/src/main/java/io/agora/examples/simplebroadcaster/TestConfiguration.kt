package io.agora.examples.simplebroadcaster

import androidx.compose.runtime.Immutable

enum class AudienceType(val displayName: String) {
    INTERACTIVE("Interactive (ultra-low)"),
    BROADCAST("Broadcast (low)")
}

enum class AudioProfileOption(val displayName: String) {
    DEFAULT("Default"),
    SPEECH_STANDARD("Speech Standard"),
    MUSIC_STANDARD("Music Standard"),
    MUSIC_STANDARD_STEREO("Music Standard Stereo"),
    MUSIC_HIGH_QUALITY("Music High Quality"),
    MUSIC_HIGH_QUALITY_STEREO("Music High Quality Stereo"),
    IOT("IoT (16 kHz, mono, AEC)")
}

enum class AudioScenarioOption(val displayName: String) {
    DEFAULT("Default (auto match)"),
    GAME_STREAMING("Game Streaming / music"),
    CHATROOM("Chat Room"),
    CHORUS("Chorus (ultra-low latency)"),
    MEETING("Meeting"),
    AI_SERVER("AI Server (preview)"),
    AI_CLIENT("AI Client")
}

enum class VideoResolutionPreset(
    val displayName: String,
    val width: Int,
    val height: Int
) {
    P720X1280("720 × 1280 (portrait)", 720, 1280),
    P1080X1920("1080 × 1920 (portrait)", 1080, 1920),
    P480X848("480 × 848 (portrait)", 480, 848),
    P360X640("360 × 640 (portrait)", 360, 640),
    L1280X720("1280 × 720 (landscape)", 1280, 720),
    L1920X1080("1920 × 1080 (landscape)", 1920, 1080),
    L848X480("848 × 480 (landscape)", 848, 480),
    L640X360("640 × 360 (landscape)", 640, 360);

    val longestEdge: Int get() = maxOf(width, height)
}

enum class VideoFrameRateOption(val displayName: String, val fps: Int) {
    FPS_1("1 fps", 1),
    FPS_7("7 fps", 7),
    FPS_10("10 fps", 10),
    FPS_15("15 fps", 15),
    FPS_24("24 fps", 24),
    FPS_30("30 fps", 30),
    FPS_60("60 fps", 60)
}

@Immutable
data class TestConfiguration(
    val appId: String = "",
    val token: String = "",
    val channelName: String = "simplebroadcaster",
    val useStringUid: Boolean = false,
    val stringUidPrefix: String = "user",
    val uidStart: Int = 0,
    val hostsCount: Int = 1,
    val audiencesCount: Int = 0,
    val audienceType: AudienceType = AudienceType.INTERACTIVE,
    /** Seconds between each audience join (web: audienceJoinInterval). 0 = all at once after hosts. */
    val audienceJoinIntervalSec: Double = 0.0,
    /** Seconds each host publishes before leaving when cycling; 0 = no cycling (web: hostPublishDuration). */
    val hostPublishDurationSec: Double = 0.0,
    /** Seconds between leave and rejoin when cycling (web: hostRejoinInterval). */
    val hostRejoinIntervalSec: Double = 0.0,
    /** Each host N delays its first cycle by N × this many seconds (web: hostStaggerOffset). */
    val hostStaggerOffsetSec: Double = 0.0,
    val hostRandomTiming: Boolean = false,
    /** When [hostRandomTiming], max publish duration; 0 = use min only. */
    val hostPublishMaxSec: Double = 0.0,
    /** When [hostRandomTiming], max rejoin gap; 0 = use min only. */
    val hostRejoinMaxSec: Double = 0.0,
    /** Comma-separated region keys (same names as web geofence multi-select). Union bitmask at engine init. */
    val geoRegionsCsv: String = "",
    val publishAudio: Boolean = true,
    val useSyntheticAudio: Boolean = true,
    val publishCamera: Boolean = false,
    val replicateCameraToAllHostsViaCustomVideo: Boolean = true,
    val videoResolution: VideoResolutionPreset = VideoResolutionPreset.P720X1280,
    val videoFrameRate: VideoFrameRateOption = VideoFrameRateOption.FPS_30,
    val audioProfile: AudioProfileOption = AudioProfileOption.DEFAULT,
    val audioScenario: AudioScenarioOption = AudioScenarioOption.DEFAULT,
    val testDurationSeconds: Int = 60
) {
    val totalConnections: Int
        get() = maxOf(0, hostsCount) + maxOf(0, audiencesCount)

    fun sanitizedStringUidPrefix(): String {
        val t = stringUidPrefix.trim()
        return if (t.isEmpty()) "user" else t
    }

    fun stringAccountForHost(index: Int): String =
        "${sanitizedStringUidPrefix()}-$index"

    fun stringAccountForAudience(index: Int): String =
        "${sanitizedStringUidPrefix()}-${hostsCount + index}"

    fun hostCyclingEnabled(): Boolean =
        hostsCount > 0 && (hostPublishDurationSec > 0 || hostRandomTiming)

    fun parsedGeoRegionKeys(): List<String> =
        geoRegionsCsv.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
}
