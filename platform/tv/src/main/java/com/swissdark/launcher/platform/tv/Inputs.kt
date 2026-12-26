package com.swissdark.launcher.platform.tv

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import com.swissdark.launcher.domain.InputsRepository
import com.swissdark.launcher.domain.LaunchResult
import com.swissdark.launcher.domain.TvInput

private val HW = Regex("/HW(\\d+)$")

/** Lists the TV's inputs. Switching goes through TCL's own TV app (com.tcl.tv), which handles passthrough channel URIs. */
class InputsAdapter(private val context: Context) : InputsRepository {
    private val tim: TvInputManager? = context.getSystemService(TvInputManager::class.java)

    /** In the order they are listed. */
    private enum class Port { HDMI, AV, OTHER, TUNER }

    private fun port(info: TvInputInfo): Port = when (info.type) {
        TvInputInfo.TYPE_HDMI -> Port.HDMI
        TvInputInfo.TYPE_COMPOSITE, TvInputInfo.TYPE_SVIDEO, TvInputInfo.TYPE_COMPONENT, TvInputInfo.TYPE_SCART -> Port.AV
        TvInputInfo.TYPE_TUNER -> Port.TUNER
        else -> if (info.isPassthroughInput) Port.OTHER else Port.TUNER
    }

    /** Hardware inputs come from a system TV input service; apps (Play Movies, VLC, IPTV) publish theirs too. */
    private fun isSystem(info: TvInputInfo): Boolean =
        (info.serviceInfo?.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0

    /** "…/HW15" gives 15: the HAL device id, in port order on TCL/Amlogic firmware. */
    private fun hwNumber(id: String): Int = HW.find(id)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE

    /** HDMI ports in order, then AV, then one entry for the system tuner. */
    override fun inputs(): List<TvInput> {
        val list = try {
            tim?.tvInputList.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        // HDMI-CEC devices are child inputs of the port they are plugged into.
        val devices = list.filter { it.parentId != null }.groupBy { it.parentId }
        val ports = list.filter { it.parentId == null && isSystem(it) }.sortedBy { hwNumber(it.id) }.groupBy(::port)
        val hdmi = ports[Port.HDMI].orEmpty().mapIndexed { i, info -> external(info, "HDMI ${i + 1}", devices) }
        val av = ports[Port.AV].orEmpty().map { external(it, "AV", devices) }
        val other = ports[Port.OTHER].orEmpty().map { external(it, it.loadLabel(context).toString(), devices) }
        val tuner = ports[Port.TUNER].orEmpty().take(1)
            .map { TvInput(it.id, it.loadCustomLabel(context)?.toString() ?: "TV", "Antenna", connected = true, isTuner = true) }
        return hdmi + av + other + tuner
    }

    private fun external(info: TvInputInfo, name: String, devices: Map<String?, List<TvInputInfo>>): TvInput {
        val state = try { tim?.getInputState(info.id) } catch (_: Exception) { null }
        val standby = state == TvInputManager.INPUT_STATE_CONNECTED_STANDBY
        val connected = standby || state == TvInputManager.INPUT_STATE_CONNECTED
        val plugged = devices[info.id].orEmpty().map { (it.loadCustomLabel(context) ?: it.loadLabel(context)).toString() }.filter { it.isNotBlank() }
        val detail = when {
            // The inputs panel splits this text at the dots.
            plugged.isNotEmpty() -> (plugged + if (standby) "Standby" else "On").joinToString(" · ")
            standby -> "Standby"
            connected -> "Connected"
            else -> "Nothing connected"
        }
        val custom = info.loadCustomLabel(context)?.toString()?.takeIf { it.isNotBlank() }
        return TvInput(info.id, custom ?: name, detail, connected, isTuner = false)
    }

    override fun switchTo(input: TvInput): LaunchResult {
        val uri = if (input.isTuner) TvContract.buildChannelsUriForInput(input.id) else TvContract.buildChannelUriForPassthroughInput(input.id)
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            LaunchResult.Ok
        } catch (_: Exception) {
            val tvApp = context.packageManager.getLeanbackLaunchIntentForPackage("com.tcl.tv")
                ?: return LaunchResult.Failed("Couldn’t switch to ${input.label}. Restart the TV and try again.")
            context.startActivity(tvApp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            LaunchResult.OpenedAppHome
        }
    }
}
