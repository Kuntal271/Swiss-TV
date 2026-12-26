package com.swissdark.launcher.data

import com.swissdark.launcher.domain.LauncherSettings
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.Assert.assertEquals
import org.junit.Test

/** settings.pb on the TV is read by field order: a field added anywhere but last loses the owner's settings. */
@OptIn(ExperimentalSerializationApi::class)
class SettingsCompatTest {
    /** Field order of build 431040. */
    private val shipped = listOf(
        "pinned", "hidden", "customOrder", "myServices", "wallpaperBySlot", "dimBySlot", "showUpNext", "removedUpNext",
        "tmdbKey", "lastInput", "sleepMinutes", "searchIntentApps", "showLatencyOverlay", "omdbKey", "clearContinueOnOff",
        "continueClearedAt", "iconPack", "textScale", "weatherCity",
    )

    @Test fun shippedFieldsKeepTheirPlace() {
        val d = LauncherSettings.serializer().descriptor
        assertEquals(shipped, (0 until shipped.size).map { d.getElementName(it) })
    }

    @Test fun roundTrip() {
        val s = LauncherSettings(textScale = 1.3f, weatherCity = "pune", geminiKey = "k")
        val pb = ProtoBuf
        assertEquals(s, pb.decodeFromByteArray(LauncherSettings.serializer(), pb.encodeToByteArray(LauncherSettings.serializer(), s)))
    }
}
