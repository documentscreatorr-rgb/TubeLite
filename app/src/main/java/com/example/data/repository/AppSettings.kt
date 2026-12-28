package com.example.data.repository

/**
 * Snapshot of all YouTube playback, appearance, privacy, and stability preferences
 * stored locally in SharedPreferences.
 */
data class AppSettings(
    val adBlockEnabled: Boolean = true,
    val autoPipEnabled: Boolean = true,
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val defaultPlaybackSpeed: Float = 1.0f,
    val autoCaptionsEnabled: Boolean = false,
    val loopVideoEnabled: Boolean = false,
    val hideShortsEnabled: Boolean = false,
    val playbackInFeedsEnabled: Boolean = true,
    val cleanPlayerEnabled: Boolean = false,
    val swipeRefreshEnabled: Boolean = true,
    val keepScreenOnEnabled: Boolean = true,
    val pauseHistoryEnabled: Boolean = false,
    val incognitoModeEnabled: Boolean = false,
    val preferredRegionCode: String = ""
) {
    companion object {
        val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

        val REGION_OPTIONS: List<Pair<String, String>> = listOf(
            "" to "Auto (System)",
            "US" to "United States",
            "IN" to "India",
            "GB" to "United Kingdom",
            "CA" to "Canada",
            "AU" to "Australia",
            "DE" to "Germany",
            "FR" to "France",
            "JP" to "Japan",
            "BR" to "Brazil"
        )

        fun formatSpeed(speed: Float): String {
            return if (speed == 1.0f) "1.0x (Normal)"
            else if (speed == 2.0f) "2.0x"
            else "${speed}x"
        }

        fun formatRegion(code: String): String {
            return REGION_OPTIONS.firstOrNull { it.first == code }?.second ?: "Auto (System)"
        }
    }
}
