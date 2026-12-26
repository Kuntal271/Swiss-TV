package com.swissdark.launcher.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import android.util.LruCache
import com.swissdark.launcher.data.PreparedBackdrop.Kind
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.platform.tv.BannerArt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.nio.ByteBuffer

/** A full-screen picture for a Continue watching card: a HARDWARE bitmap, already darkened. */
class PreparedBackdrop(val bitmap: Bitmap, val kind: Kind) {
    enum class Kind { BACKGROUND, POSTER, WASH }
}

/**
 * Finds pictures for Continue watching cards: the one Home puts behind a focused card, and better
 * art for the card itself.
 *
 * A picture is looked up once per card and its URL remembered. Only confident matches count: the
 * exact name, or the one show that has the episode. Without one, the card's own image becomes the
 * backdrop: as it is when it is large enough, else blurred to a wash of colour.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackdropArt(
    private val context: Context,
    private val sources: TitleSources,
    private val http: OkHttpClient,
    private val banners: BannerArt,
) {
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val prefs = context.getSharedPreferences("backdrops2", Context.MODE_PRIVATE)
    private val imdb = ImdbSuggest(http)
    private val cache = LruCache<String, PreparedBackdrop>(4)
    private val lock = Mutex()

    /** The backdrop for [item], or null when there is nothing usable. Never throws. */
    suspend fun bitmapFor(item: ContinueItem): Bitmap? {
        val key = lookupKey(item) + "|" + item.artKey
        cache.get(key)?.let { return it.bitmap }
        return lock.withLock {
            val art = cache.get(key) ?: quietly("backdrop for ${item.key}") { prepare(item) }?.also { cache.put(key, it) }
            art?.bitmap
        }
    }

    fun trim() = cache.evictAll()

    data class CardArt(val url: String, val showName: String? = null, val season: Int? = null, val episode: Int? = null)

    /**
     * Art for the card itself. With [episodeStyle] the card is named after an episode ("No
     * Strings"): its still comes first, along with the show and numbers it belongs to, and IMDb
     * may only answer with a series, since a film called the same is a different thing. Never throws.
     */
    suspend fun cardArt(item: ContinueItem, episodeStyle: Boolean): CardArt? {
        if (episodeStyle) quietly("episode of ${item.name}") { episodeStill(item) }?.let { return it }
        val url = quietly("art for ${item.name}") { resolveUrl(item)?.first }
            ?: quietly("poster for ${item.name}") { imdb.artUrl(item.name, seriesOnly = episodeStyle) }
        return url?.let { CardArt(it) }
    }

    private suspend fun episodeStill(item: ContinueItem): CardArt? {
        resolveUrl(item) // remembers the show
        val show = rememberedShow(item)?.let { sources.tvmaze.show(it) } ?: return null
        val (url, season, number) = BackdropMatch.episodeImage(show, episodeName(item) ?: item.name, item.season, item.episode) ?: return null
        return CardArt(url, show.str("name").orEmpty(), season, number)
    }

    /** Null on failure. */
    private suspend fun <T> quietly(what: String, block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed", e)
        null
    }

    private suspend fun prepare(item: ContinueItem): PreparedBackdrop? {
        resolveUrl(item)?.let { (url, kind) ->
            val bytes = quietly(url) { fetchBytes(url) }
            val bmp = bytes?.let { withContext(io) { render(it, kind) } }
            if (bmp != null) return PreparedBackdrop(bmp, kind)
        }
        val cardBytes = item.artKey.takeIf { it.startsWith("http") }?.let { quietly(it) { fetchBytes(it) } }
        return withContext(io) {
            sharpFromCard(item, cardBytes)?.let { PreparedBackdrop(it, Kind.BACKGROUND) }
                ?: washFromCard(item, cardBytes)?.let { PreparedBackdrop(it, Kind.WASH) }
        }
    }

    /** A card is renamed once its show is known, which starts a fresh lookup. */
    private fun lookupKey(item: ContinueItem) =
        item.key + "|" + BackdropMatch.norm(item.name) + "|" + BackdropMatch.norm(item.subtitle.orEmpty())

    /** The remembered picture, else a new [lookup]. A miss is remembered for a day; a network failure is not. */
    private suspend fun resolveUrl(item: ContinueItem): Pair<String, Kind>? {
        if (!BackdropMatch.lookupWorthy(item)) return null
        val key = "u2:" + lookupKey(item)
        // "<time>\u001F<kind>|<url>", or nothing after the separator for a miss.
        prefs.getString(key, null)?.let { v ->
            val at = v.substringBefore('\u001F').toLongOrNull() ?: 0L
            val found = v.substringAfter('\u001F', "")
            if (found.isEmpty()) {
                if (System.currentTimeMillis() - at < MISS_TTL_MS) return null
            } else {
                val kind = Kind.entries.firstOrNull { it.name == found.substringBefore('|') }
                if (kind != null) return found.substringAfter('|') to kind
            }
        }
        val found = try {
            lookup(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "lookup ${item.name} failed", e)
            return null
        }
        prefs.edit().putString(key, "${System.currentTimeMillis()}\u001F" + found?.let { (url, kind) -> "${kind.name}|$url" }.orEmpty()).apply()
        return found
    }

    private suspend fun lookup(item: ContinueItem): Pair<String, Kind>? {
        item.title?.let { ref ->
            val details = quietly("details of ${ref.name}") { sources.details(ref) }
            details?.backdropUrl?.let { return it to Kind.BACKGROUND }
            details?.posterUrl?.let { return it to Kind.POSTER }
        }
        // An episode's name must not be looked up as a show's: "No Strings" is also an unrelated series.
        val namedAfterEpisode = item.service.packageName == CRUNCHYROLL ||
            (item.season != null && item.episode != null && item.title == null)
        if (!namedAfterEpisode) lookupByName(item)?.let { return it }
        val episode = episodeName(item) ?: if (namedAfterEpisode) item.name.trim() else return null
        val show = showWithEpisode(item, episode) ?: return null
        rememberShow(item, show.int("id"))
        return BackdropMatch.imageFor(show)
    }

    /** The subtitle, once the card is named after its show. */
    private fun episodeName(item: ContinueItem): String? = item.subtitle?.trim()?.takeIf { it.isNotEmpty() }

    private suspend fun lookupByName(item: ContinueItem): Pair<String, Kind>? {
        val name = item.name.trim()
        val hits = sources.tvmaze.searchShows(name).map { it.second }
        BackdropMatch.pickShow(name, hits, item.service.packageName)?.let { hit ->
            val id = hit.int("id")
            rememberShow(item, id)
            BackdropMatch.imageFor(id?.let { sources.tvmaze.show(it) } ?: hit)?.let { return it }
        }
        if (!sources.omdb.hasKey) return null
        val o = quietly("OMDb for $name") { sources.omdb.byTitle(name) } ?: return null
        if (BackdropMatch.norm(o.str("Title").orEmpty()) != BackdropMatch.norm(name)) return null
        return OmdbParse.poster(o)?.let { it to Kind.POSTER }
    }

    /**
     * The show [episode] is from, by TVmaze's episode lists: first among those already known or
     * that OMDb gives, then among those that web results name next to the episode.
     */
    private suspend fun showWithEpisode(item: ContinueItem, episode: String): JsonObject? {
        suspend fun among(ids: Collection<Int>): JsonObject? {
            val shows = ids.take(5).mapNotNull { id -> quietly("show $id") { sources.tvmaze.show(id) } }
            return BackdropMatch.pickByEpisode(shows, episode, item.season, item.episode)
        }

        val known = LinkedHashSet<Int>()
        rememberedShow(item)?.let { known += it }
        if (sources.omdb.hasKey) {
            val found = quietly("OMDb episodes") { sources.omdb.searchEpisodes(episode) }
            for (id in BackdropMatch.omdbEpisodeIds(found, episode).take(4)) {
                val series = quietly("series of $id") { sources.omdb.seriesOf(id) } ?: continue
                quietly("show of $id") { sources.tvmaze.lookupImdb(series) }?.int("id")?.let { known += it }
            }
        }
        among(known)?.let { return it }

        val named = LinkedHashSet<Int>()
        for (name in quietly("web search") { webShowNames(episode, item.serviceName) }.orEmpty().take(3)) {
            quietly("shows called $name") { sources.tvmaze.searchShows(name) }?.take(2)?.mapNotNullTo(named) { (_, show) -> show.int("id") }
        }
        return among(named - known)
    }

    /** Show names that web results pair with this episode title, most frequent first. */
    private suspend fun webShowNames(episode: String, service: String): List<String> {
        val q = URLEncoder.encode("\"$episode\" $service episode", "UTF-8")
        val req = Request.Builder().url("https://html.duckduckgo.com/html/?q=$q")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 12) SwissHome").build()
        val html = String(http.fetchBytes(req), Charsets.UTF_8)
        return BackdropMatch.showNamesFromResults(BackdropMatch.resultTitles(html), episode)
    }

    private fun rememberedShow(item: ContinueItem): Int? = prefs.getInt("s2:" + item.key, -1).takeIf { it > 0 }

    private fun rememberShow(item: ContinueItem, id: Int?) {
        if (id != null) prefs.edit().putInt("s2:" + item.key, id).apply()
    }

    private suspend fun fetchBytes(url: String): ByteArray = http.fetchBytes(Request.Builder().url(url).build())

    private fun source(bytes: ByteArray) = ImageDecoder.createSource(ByteBuffer.wrap(bytes))

    /** A background stays sharp; a portrait poster only gives its colours. */
    private fun render(bytes: ByteArray, kind: Kind): Bitmap? =
        if (kind == Kind.BACKGROUND) decodeCover(source(bytes), FULL_W, FULL_H)?.let { finish(it, DIM) }
        else decodeCover(source(bytes), SMALL_W, SMALL_H)?.let { wash(it, if (kind == Kind.POSTER) 3 else 6) }

    /** The card's own image, when it is a real picture rather than a logo. */
    private fun sharpFromCard(item: ContinueItem, httpBytes: ByteArray?): Bitmap? {
        val file = localFile(item.artKey)
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        when {
            httpBytes != null -> BitmapFactory.decodeByteArray(httpBytes, 0, httpBytes.size, size)
            file != null -> BitmapFactory.decodeFile(file.path, size)
        }
        if (!BackdropMatch.sharpWorthy(size.outWidth, size.outHeight)) return null
        val src = if (httpBytes != null) source(httpBytes) else ImageDecoder.createSource(file ?: return null)
        val big = size.outWidth >= 1280
        return decodeCover(src, if (big) FULL_W else SMALL_W, if (big) FULL_H else SMALL_H)?.let { finish(it, DIM) }
    }

    private fun localFile(artKey: String): File? = when {
        artKey.startsWith("file:") -> Uri.parse(artKey).path?.let(::File)
        artKey.startsWith("/") -> File(artKey)
        else -> null
    }

    private fun washFromCard(item: ContinueItem, httpBytes: ByteArray?): Bitmap? {
        val art = item.artKey
        val file = localFile(art)
        val picture = when {
            art.startsWith("banner:") -> banners.banner(art.removePrefix("banner:"), 320, 180)?.let {
                // A HARDWARE bitmap's pixels cannot be read.
                scaleCover(if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it, SMALL_W, SMALL_H)
            }
            httpBytes != null -> decodeCover(source(httpBytes), SMALL_W, SMALL_H)
            file != null -> decodeCover(ImageDecoder.createSource(file), SMALL_W, SMALL_H)
            art.startsWith("content:") || art.startsWith("android.resource:") ->
                decodeCover(ImageDecoder.createSource(context.contentResolver, Uri.parse(art)), SMALL_W, SMALL_H)
            else -> null
        }
        return picture?.let { wash(it, 6) }
    }

    private fun decodeCover(src: ImageDecoder.Source, w: Int, h: Int): Bitmap? = try {
        val b = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            dec.isMutableRequired = true
            val s = maxOf(w.toFloat() / info.size.width, h.toFloat() / info.size.height)
            dec.setTargetSize((info.size.width * s).toInt().coerceAtLeast(w), (info.size.height * s).toInt().coerceAtLeast(h))
        }
        scaleCover(b, w, h)
    } catch (e: Exception) {
        Log.w(TAG, "decode failed", e)
        null
    }

    /** [b] cropped and scaled to exactly [w] × [h], mutable; [b] itself is recycled unless it already fits. */
    private fun scaleCover(b: Bitmap, w: Int, h: Int): Bitmap {
        if (b.width == w && b.height == h && b.isMutable && b.config == Bitmap.Config.ARGB_8888) return b
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val s = maxOf(w.toFloat() / b.width, h.toFloat() / b.height)
        val cw = (w / s).toInt().coerceIn(1, b.width); val ch = (h / s).toInt().coerceIn(1, b.height)
        val l = (b.width - cw) / 2; val t = (b.height - ch) / 2
        Canvas(out).drawBitmap(b, Rect(l, t, l + cw, t + ch), Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        b.recycle()
        return out
    }

    private fun wash(b: Bitmap, radius: Int): Bitmap {
        val tiny = scaleCover(b, WASH_W, WASH_H)
        val px = IntArray(WASH_W * WASH_H)
        tiny.getPixels(px, 0, WASH_W, 0, 0, WASH_W, WASH_H)
        repeat(3) { BackdropMatch.boxBlur(px, WASH_W, WASH_H, radius) }
        tiny.setPixels(px, 0, WASH_W, 0, 0, WASH_W, WASH_H)
        val large = Bitmap.createScaledBitmap(tiny, SMALL_W, SMALL_H, true)
        tiny.recycle()
        // Blurring greys the colours, so they get their saturation back, and less darkening than a photo.
        val out = Bitmap.createBitmap(SMALL_W, SMALL_H, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(WASH_SATURATION) }) }
        Canvas(out).drawBitmap(large, 0f, 0f, paint)
        large.recycle()
        return finish(out, DIM * WASH_DIM)
    }

    private fun finish(sw: Bitmap, dim: Float): Bitmap {
        Canvas(sw).drawColor(Color.argb((dim * 255).toInt(), 0, 0, 0), PorterDuff.Mode.SRC_OVER)
        val hw = sw.copy(Bitmap.Config.HARDWARE, false) ?: return sw
        sw.recycle()
        return hw
    }

    companion object {
        private const val TAG = "BackdropArt"
        const val CRUNCHYROLL = WatchedStore.CRUNCHYROLL
        private const val FULL_W = 1920
        private const val FULL_H = 1080
        private const val SMALL_W = 960
        private const val SMALL_H = 540
        private const val WASH_W = 192
        private const val WASH_H = 108
        private const val DIM = 0.62f
        private const val WASH_DIM = 0.7f
        private const val WASH_SATURATION = 1.35f
        private const val MISS_TTL_MS = 24 * 60 * 60_000L
    }
}
