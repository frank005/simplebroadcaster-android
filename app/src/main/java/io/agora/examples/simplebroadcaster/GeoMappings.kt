package io.agora.examples.simplebroadcaster

/**
 * Maps the web app's geofence region keys (see simplebroadcaster/index.html) to Agora RTC area
 * bitmasks. Multiple selections are OR'd (union). Applied once at [io.agora.rtc2.RtcEngineConfig.mAreaCode].
 *
 * Values match Agora Video SDK area codes (see geofencing docs).
 */
object GeoMappings {

    private const val AREA_CN = 0x00000001
    private const val AREA_NA = 0x00000002
    private const val AREA_EU = 0x00000004
    private const val AREA_AS = 0x00000008
    private const val AREA_JP = 0x00000010
    private const val AREA_IN = 0x00000020
    private const val AREA_GLOB = -0x1 // 0xFFFFFFFF

    fun rtcAreaCodeMask(regionKeys: List<String>): Int {
        val keys = regionKeys.map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        if (keys.isEmpty()) return AREA_GLOB
        if (keys.size == 1 && keys[0] == "GLOBAL") return AREA_GLOB

        var mask = 0
        for (key in keys.distinct()) {
            mask = mask or when (key) {
                "GLOBAL" -> AREA_GLOB
                "CHINA" -> AREA_CN
                "ASIA" -> AREA_AS
                "EUROPE" -> AREA_EU
                "NORTH_AMERICA", "US" -> AREA_NA
                "JAPAN" -> AREA_JP
                "INDIA" -> AREA_IN
                "AFRICA", "OCEANIA", "SOUTH_AMERICA", "HKMC", "OVERSEA" -> AREA_AS
                else -> AREA_GLOB
            }
        }
        return if (mask == 0) AREA_GLOB else mask
    }
}
