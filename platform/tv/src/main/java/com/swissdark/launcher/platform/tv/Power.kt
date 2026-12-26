package com.swissdark.launcher.platform.tv

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context

/**
 * Puts the TV on standby. An app cannot press the power key, so setup.sh makes this one a device
 * admin ("force lock" only); locking then turns the screen off just as the remote does.
 */
class PowerAdmin(context: Context) {
    private val admin = ComponentName(context, "com.swissdark.launcher.PowerAdmin")
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)

    /** False when the device admin is not active. */
    fun lockNow(): Boolean = try {
        dpm.isAdminActive(admin).also { active -> if (active) dpm.lockNow() }
    } catch (_: Exception) {
        false
    }
}
