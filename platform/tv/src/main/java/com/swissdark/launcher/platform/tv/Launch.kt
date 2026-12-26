package com.swissdark.launcher.platform.tv

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings

/** Starts other apps. */
class LaunchAdapter(private val context: Context, private val packages: PackagesAdapter) {
    private val pm = context.packageManager

    /** Set by the UI: the transition for the next start. Null, or returning null, means the system's own. */
    var launchOptions: (() -> Bundle?)? = null

    fun start(i: Intent): Boolean = try {
        val opts = try { launchOptions?.invoke() } catch (_: Exception) { null }
        context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), opts)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun launchComponent(component: String): Boolean = packages.launchIntent(component)?.let(::start) ?: false

    fun launchPackage(pkg: String): Boolean {
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return false
        return start(i)
    }

    fun openUri(uri: String, pkg: String?): Boolean {
        val i = try {
            if (uri.startsWith("intent:")) Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        } catch (_: Exception) {
            return false
        }
        if (pkg != null) i.setPackage(pkg)
        return start(i)
    }

    /** The routes a streaming app might take a title search through, best first. */
    private fun searchIntents(pkg: String, query: String): List<Intent> {
        val q = Uri.encode(query)
        val out = ArrayList<Intent>()
        when (pkg) {
            "com.google.android.youtube.tv" ->
                out += Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$q")).setPackage(pkg)
            "com.netflix.ninja" ->
                out += Intent(Intent.ACTION_VIEW, Uri.parse("https://www.netflix.com/search?q=$q")).setPackage(pkg)
        }
        out += Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, query)
        out += Intent("android.search.action.GLOBAL_SEARCH").setPackage(pkg).putExtra(SearchManager.QUERY, query)
        return out
    }

    private fun resolves(i: Intent) = pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) != null

    fun acceptsSearch(pkg: String): Boolean = searchIntents(pkg, "test").any(::resolves)

    fun search(pkg: String, query: String): Boolean = searchIntents(pkg, query).any { resolves(it) && start(it) }

    fun youtube(videoKey: String): Boolean {
        val url = "https://www.youtube.com/watch?v=$videoKey"
        return openUri(url, "com.google.android.youtube.tv") || openUri(url, null)
    }

    fun systemSettings(): Boolean = start(Intent(Settings.ACTION_SETTINGS))
}
