package io.agora.examples.simplebroadcaster

import io.agora.rtc2.Constants

fun AudienceType.audienceLatencyLevel(): Int = when (this) {
    AudienceType.INTERACTIVE -> Constants.AUDIENCE_LATENCY_LEVEL_ULTRA_LOW_LATENCY
    AudienceType.BROADCAST -> Constants.AUDIENCE_LATENCY_LEVEL_LOW_LATENCY
}

fun AudioProfileOption.toAgoraProfile(): Int = when (this) {
    AudioProfileOption.DEFAULT -> Constants.AUDIO_PROFILE_DEFAULT
    AudioProfileOption.SPEECH_STANDARD -> Constants.AUDIO_PROFILE_SPEECH_STANDARD
    AudioProfileOption.MUSIC_STANDARD -> Constants.AUDIO_PROFILE_MUSIC_STANDARD
    AudioProfileOption.MUSIC_STANDARD_STEREO -> Constants.AUDIO_PROFILE_MUSIC_STANDARD_STEREO
    AudioProfileOption.MUSIC_HIGH_QUALITY -> Constants.AUDIO_PROFILE_MUSIC_HIGH_QUALITY
    AudioProfileOption.MUSIC_HIGH_QUALITY_STEREO -> Constants.AUDIO_PROFILE_MUSIC_HIGH_QUALITY_STEREO
    AudioProfileOption.IOT -> Constants.AUDIO_PROFILE_DEFAULT
}

fun AudioScenarioOption.toAgoraScenario(): Int = when (this) {
    AudioScenarioOption.DEFAULT -> Constants.AUDIO_SCENARIO_DEFAULT
    AudioScenarioOption.GAME_STREAMING -> Constants.AUDIO_SCENARIO_GAME_STREAMING
    AudioScenarioOption.CHATROOM -> Constants.AUDIO_SCENARIO_CHATROOM
    AudioScenarioOption.CHORUS -> Constants.AUDIO_SCENARIO_CHORUS
    AudioScenarioOption.MEETING -> Constants.AUDIO_SCENARIO_MEETING
    AudioScenarioOption.AI_SERVER -> Constants.AUDIO_SCENARIO_AI_SERVER
    AudioScenarioOption.AI_CLIENT -> Constants.AUDIO_SCENARIO_AI_CLIENT
}
