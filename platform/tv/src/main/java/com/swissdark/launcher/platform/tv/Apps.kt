package com.swissdark.launcher.platform.tv

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.LruCache
import com.swissdark.launcher.domain.AppArt
import java.util.concurrent.ConcurrentHashMap

/** One launchable activity on the TV. */
data class InstalledApp(val component: String, val packageName: String, val label: String)

class PackagesAdapter(private val context: Context) {
    private val pm = context.packageManager

    /** One entry per package, its TV activity first; phone apps with only a LAUNCHER entry count too. */
    fun launchable(): List<InstalledApp> {
        val out = LinkedHashMap<String, InstalledApp>()
        for (app in query(Intent.CATEGORY_LEANBACK_LAUNCHER)) out[app.packageName] = app
        for (app in query(Intent.CATEGORY_LAUNCHER)) out.putIfAbsent(app.packageName, app)
        return out.values.toList()
    }

    private fun query(category: String): List<InstalledApp> =
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .map {
                val ai = it.activityInfo
                InstalledApp(ComponentName(ai.packageName, ai.name).flattenToShortString(), ai.packageName, it.loadLabel(pm).toString().trim())
            }

    fun launchIntent(component: String): Intent? {
        val cn = ComponentName.unflattenFromString(component) ?: return null
        return Intent(Intent.ACTION_MAIN)
            .setComponent(cn)
            .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }

    /** Calls [onChange] for every package added, removed, changed or replaced, for the life of the process. */
    fun watch(onChange: () -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = onChange()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
    }
}

/** App banners and tile art, scaled once to the size they are drawn at and kept as HARDWARE bitmaps. */
class BannerArt(private val context: Context) : AppArt {
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val noBanner: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val noTile: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun banner(packageName: String, width: Int, height: Int): Bitmap? {
        val key = bannerKey(packageName, width, height)
        cache.get(key)?.let { return it }
        if (packageName in noBanner) return null
        val d = loadBanner(packageName) ?: run { noBanner += packageName; return null }
        val sw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val iw = d.intrinsicWidth.takeIf { it > 0 } ?: width
        val ih = d.intrinsicHeight.takeIf { it > 0 } ?: height
        val scale = maxOf(width.toFloat() / iw, height.toFloat() / ih)
        val dw = (iw * scale).toInt(); val dh = (ih * scale).toInt()
        val l = (width - dw) / 2; val t = (height - dh) / 2
        d.setBounds(l, t, l + dw, t + dh)
        d.draw(Canvas(sw))
        return store(key, sw)
    }

    /**
     * The activity's or the app's own TV banner. Null when there is none: Android would hand back
     * its default robot, which is worse than the app's logo.
     */
    private fun loadBanner(packageName: String): Drawable? = try {
        val pm = context.packageManager
        val app = pm.getApplicationInfo(packageName, 0)
        val cn = pm.getLeanbackLaunchIntentForPackage(packageName)?.component
        val ofActivity = cn?.let { runCatching { pm.getActivityInfo(it, 0) }.getOrNull() }?.banner ?: 0
        val res = if (ofActivity != 0) ofActivity else app.banner
        when {
            res == 0 || isGenericBanner(pm, app, res) -> null
            cn != null && ofActivity != 0 -> pm.getActivityBanner(cn)
            else -> pm.getApplicationBanner(app)
        }
    } catch (_: Exception) {
        null
    }

    /** The framework's placeholder, or a vendor's stock "Android TV" art. */
    private fun isGenericBanner(pm: PackageManager, app: ApplicationInfo, res: Int): Boolean {
        if (res ushr 24 == FRAMEWORK_PACKAGE_ID) return true
        val name = runCatching { pm.getResourcesForApplication(app).getResourceEntryName(res) }.getOrNull() ?: return false
        return name.contains("default", ignoreCase = true) || name.contains("generic", ignoreCase = true)
    }

    override fun cachedTile(component: String, width: Int, height: Int, iconPack: String): Bitmap? =
        cache.get(tileKey(component, width, height, iconPack))
            ?: if (iconPack.isEmpty()) cache.get(bannerKey(component.substringBefore('/'), width, height)) else null

    override fun tile(component: String, width: Int, height: Int, iconPack: String): Bitmap? {
        cachedTile(component, width, height, iconPack)?.let { return it }
        val key = tileKey(component, width, height, iconPack)
        if (key in noTile) return null
        fun icon(pack: String) = runCatching { IconTileRenderer.render(context, component, pack, width, height) }.getOrNull()
        val fromPack = if (iconPack.isEmpty()) null else icon(iconPack)
        if (fromPack == null) banner(component.substringBefore('/'), width, height)?.let { return it }
        val sw = fromPack ?: icon("") ?: run { noTile += key; return null }
        return store(key, sw)
    }

    private fun store(key: String, sw: Bitmap): Bitmap {
        val hw = sw.copy(Bitmap.Config.HARDWARE, false) ?: sw
        if (hw !== sw) sw.recycle()
        cache.put(key, hw)
        return hw
    }

    private fun bannerKey(pkg: String, width: Int, height: Int) = "$pkg@${width}x$height"
    private fun tileKey(component: String, width: Int, height: Int, iconPack: String) = "$TILE$component|$iconPack@${width}x$height"

    fun trim() = cache.evictAll()

    /** Drops everything but the tiles of [components] and the banners of [packages]. */
    fun trimExcept(components: Set<String>, packages: Set<String>) {
        for (k in cache.snapshot().keys) {
            val keep = if (k.startsWith(TILE)) k.removePrefix(TILE).substringBefore('|') in components
            else k.substringBefore('@') in packages
            if (!keep) cache.remove(k)
        }
    }

    /** An app update can add a banner: look again after packages change. */
    fun forgetMisses() {
        noBanner.clear()
        noTile.clear()
        IconPacks.forget()
    }

    private companion object {
        const val TILE = "tile:"
        const val FRAMEWORK_PACKAGE_ID = 0x01
    }
}

/** Is this launcher the Home app? A TCL or Google update can silently change that. */
class HomeRoleAdapter(private val context: Context) {
    /** True when Home resolves to us, or when the accessibility fallback is on to catch Home presses. */
    fun isHome(): Boolean = currentHome() == context.packageName || fallbackEnabled()

    private fun currentHome(): String? {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }

    private fun fallbackEnabled(): Boolean {
        val on = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return on.split(':').any { it.startsWith(context.packageName + "/") }
    }
}
