package com.swissdark.launcher.platform.tv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import com.swissdark.launcher.domain.LaunchResult
import com.swissdark.launcher.domain.PictureMode
import com.swissdark.launcher.domain.QuickSettingsController
import com.swissdark.launcher.domain.SoundMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A third-party app cannot set TCL's picture and sound modes, so each control opens the closest
 * settings page this firmware has, else Android's settings.
 */
class TclSettingsAdapter(private val context: Context, private val launch: LaunchAdapter) : QuickSettingsController {
    private val _picture = MutableStateFlow<PictureMode?>(null)
    private val _sound = MutableStateFlow<SoundMode?>(null)
    override val pictureMode: StateFlow<PictureMode?> = _picture
    override val soundMode: StateFlow<SoundMode?> = _sound

    override fun setPicture(mode: PictureMode): LaunchResult {
        _picture.value = mode
        return open(PICTURE)
    }

    override fun setSound(mode: SoundMode): LaunchResult {
        _sound.value = mode
        return open(SOUND)
    }

    override fun setSleep(minutes: Int): LaunchResult = open(SLEEP)

    override fun pictureOff(): LaunchResult = open(PICTURE_OFF)

    private fun open(routes: List<Route>): LaunchResult {
        val page = routes.map { it.toIntent() }
            .firstOrNull { context.packageManager.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY) != null }
        return if (launch.start(page ?: Intent(Settings.ACTION_SETTINGS))) LaunchResult.OpenedAppHome
        else LaunchResult.Failed("Couldn’t open the TV’s settings. Use the settings button on the remote.")
    }

    /** [activity] is a class inside com.android.tv.settings. */
    private class Route(val action: String, val activity: String? = null) {
        fun toIntent() = Intent(action).apply { if (activity != null) setClassName("com.android.tv.settings", activity) }
    }

    /** Best first. Probed on the G09_4K_GB firmware, where TCL's pages live inside com.android.tv.settings. */
    private companion object {
        const val DISPLAY = "android.settings.DISPLAY_SETTINGS"
        const val TV_SOUND = "com.android.tv.action.VIEW_SOUND_SETTINGS"
        const val ANDROID_SOUND = "android.settings.SOUND_SETTINGS"

        val PICTURE = listOf(Route(DISPLAY, "com.tcl.settings.PictureActivity"), Route(DISPLAY))
        val SOUND = listOf(Route(TV_SOUND, "com.tcl.settings.SoundActivity"), Route(TV_SOUND), Route(ANDROID_SOUND))
        val SLEEP = listOf(Route("com.android.tv.settings.action.ENERGY_SAVING"), Route(DISPLAY))
        val PICTURE_OFF = listOf(Route(TV_SOUND), Route(ANDROID_SOUND))
    }
}
