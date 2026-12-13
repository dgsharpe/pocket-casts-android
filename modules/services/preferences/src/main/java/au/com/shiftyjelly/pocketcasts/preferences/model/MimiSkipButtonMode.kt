package au.com.shiftyjelly.pocketcasts.preferences.model

import androidx.annotation.StringRes
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/** When the player offers a "Skip …" button for a mimi-hub segment that auto-skip didn't jump past. */
enum class MimiSkipButtonMode(val preferenceString: String, @StringRes val titleRes: Int) {
    /** Never. */
    Off("off", LR.string.settings_advanced_mimi_skip_button_off),

    /** Kinds skipped for the show, when seeking landed in one (or it's an unconfirmed long one, never auto-skipped). */
    AutoSkipKinds("auto_skip_kinds", LR.string.settings_advanced_mimi_skip_button_auto_skip_kinds),

    /** As [AutoSkipKinds], plus every ad break, however playback got there. */
    Ads("ads", LR.string.settings_advanced_mimi_skip_button_ads),

    /** Every marked segment, however playback got there. */
    AllMarked("all_marked", LR.string.settings_advanced_mimi_skip_button_all_marked),
    ;

    companion object {
        fun fromPreferenceString(value: String?) = entries.firstOrNull { it.preferenceString == value } ?: Off
    }
}
