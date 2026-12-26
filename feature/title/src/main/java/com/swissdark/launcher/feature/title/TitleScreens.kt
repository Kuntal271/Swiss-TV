package com.swissdark.launcher.feature.title

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.swissdark.launcher.core.design.Art
import com.swissdark.launcher.core.design.ArtColor
import com.swissdark.launcher.core.design.Edge
import com.swissdark.launcher.core.design.Glyph
import com.swissdark.launcher.core.design.LocalAppArt
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.PosterTitle
import com.swissdark.launcher.core.design.ProgressBar
import com.swissdark.launcher.core.design.Scene
import com.swissdark.launcher.core.design.Stage
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TDraw
import com.swissdark.launcher.core.design.TILE_ART_H
import com.swissdark.launcher.core.design.TILE_ART_W
import com.swissdark.launcher.core.design.TextButton
import com.swissdark.launcher.core.design.TileShape
import com.swissdark.launcher.core.design.dealt
import com.swissdark.launcher.core.design.inkBlock
import com.swissdark.launcher.core.design.rememberArrival
import com.swissdark.launcher.core.design.rememberFocusInk
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.Availability
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.domain.Kind
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.TitleDetails
import com.swissdark.launcher.domain.TitleRef
import com.swissdark.launcher.domain.durationText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Immutable
class UpNextActions(val resume: () -> Unit, val remove: () -> Unit, val openEpisode: (Int) -> Unit, val back: () -> Unit)

/** A card from Home, opened up: go on watching it, take it off Home, or pick one of the next episodes. */
@Composable
fun UpNextTitleScreen(
    item: ContinueItem,
    details: TitleDetails?,
    actions: UpNextActions,
    active: Boolean,
) {
    val series = item.title?.type == MediaType.TV || item.season != null
    val episodes = details?.nextEpisodes.orEmpty().filter { it.season to it.number isAfter item }.take(3)
    val stills = details?.backdropUrl != null || episodes.any { it.stillUrl != null }
    val banner = "banner:${item.service.packageName}"
    val watch = if (item.progress != null) Way("Keep watching", "On ${item.serviceName}", banner, act = actions.resume)
    else Way("Open", item.serviceName, banner, act = actions.resume)
    val next = episodes.mapIndexed { k, e ->
        Way(
            "Episode ${e.number}",
            listOfNotNull(e.name.ifBlank { null }, e.runtimeMin?.let(::durationText)).joinToString(", "),
            if (stills) e.stillUrl ?: details?.backdropUrl else null,
        ) { actions.openEpisode(k) }
    }
    val ownArt = item.artKey.takeUnless { it.startsWith("banner:") }
    val page = Page(
        name = item.name,
        facts = item.facts(),
        synopsis = details?.synopsis.orEmpty(),
        progress = item.progress,
        art = TitleArt(details?.backdropUrl ?: ownArt, details?.posterUrl, item.artKey),
        ways = listOf(listOf(watch), next).filter { it.isNotEmpty() },
        // Keeps the button still while the episodes are looked up.
        rows = if (next.isNotEmpty() || (details == null && item.title?.type == MediaType.TV)) 2 else 1,
        buttons = listOf(Button("Take off Home", act = actions.remove)),
        note = if (item.title == null && item.season == null) "" else "If ${item.serviceName} can’t go straight to the ${if (series) "episode" else "film"}, it opens on its first page.",
    )
    TitlePoster(page, active, actions.back)
}

private infix fun Pair<Int, Int>.isAfter(item: ContinueItem): Boolean {
    val s = item.season ?: return true
    val e = item.episode ?: return true
    return first > s || (first == s && second > e)
}

private fun ContinueItem.facts(): String {
    val s = season; val e = episode
    val what = when {
        s != null && e != null -> "Season $s, episode $e" + subtitle?.let { ": $it" }.orEmpty()
        subtitle != null -> subtitle
        title?.type == MediaType.MOVIE -> "A film"
        title?.type == MediaType.TV -> "A series"
        else -> null
    }
    val p = progress
    val left = minutesLeft?.let { left ->
        if (p == null || p > 0.98f) "${durationText(left)} left" else "${durationText(left)} of ${durationText((left / (1f - p)).toInt())} left"
    }
        // Without a time, the card's own line has something to add: "Saved for later", "Watched 2 h ago".
        ?: meta.split(" · ").filterNot { it == serviceName || EpisodeCode.matches(it) }.joinToString().ifEmpty { null }
    return listOfNotNull(what, left).joinToString(". ")
}

private val EpisodeCode = Regex("""(S\d+ )?E\d+""")

@Immutable
class TitleActions(
    val watch: (Availability) -> Unit,
    val trailer: (String) -> Unit,
    val save: () -> Unit,
    val back: () -> Unit,
)

/** A film or series: what it is, who is in it and every way to watch it in India, the best one first. */
@Composable
fun TitleDetailsScreen(
    ref: TitleRef,
    details: TitleDetails?,
    failed: Boolean,
    saved: Boolean,
    actions: TitleActions,
    active: Boolean,
) {
    val slow by produceState(false) { delay(SLOW_MS); value = true }
    val page = when {
        details != null -> details.page(ref.type, saved, actions)
        failed -> Page(ref.name, "This page didn’t load. Check the TV’s internet, then go back and open it again.", listOf(Button("Go back", act = actions.back)))
        else -> Page(ref.name, if (slow) "Finding out where you can watch it" else "", emptyList())
    }
    TitlePoster(page, active, actions.back)
}

private fun TitleDetails.page(type: MediaType, saved: Boolean, actions: TitleActions): Page {
    val offers = availability.byService()
    val ways = offers.take(MAX_WAYS).map { o ->
        val a = o.first()
        val pkg = a.packageName?.takeIf { Providers.installed.isEmpty() || it in Providers.installed }
        Way(a.providerName, o.price(), pkg?.let { "banner:$it" }, Color(a.brandColor)) { actions.watch(a) }
    }
    val known = source == "TMDB"
    return Page(
        name = ref.name,
        facts = facts(type),
        synopsis = synopsis.ifBlank { "There’s no description for this one." },
        credits = credits(),
        art = TitleArt(backdropUrl, posterUrl),
        ways = ways.chunked(if (ways.size > 6) 4 else 3),
        nowhere = when {
            ways.isNotEmpty() -> ""
            known -> "You can’t stream, rent or buy this in India right now."
            else -> "We don’t know which service has this. Try searching for it in your apps."
        },
        buttons = listOfNotNull(
            trailerKey?.let { k -> Button("Watch the trailer", "play") { actions.trailer(k) } },
            Button(if (saved) "Saved for later" else "Save for later", on = saved, act = actions.save),
        ),
        note = when {
            ways.isEmpty() -> ""
            !known -> "This is the channel it was made for, so it may have moved."
            availability.any { it.kind == Kind.RENT || it.kind == Kind.BUY } -> "The service sets the price and may change it."
            else -> ""
        },
    )
}

private const val SLOW_MS = 700L
/** Two rows of four is all the page has room for. */
private const val MAX_WAYS = 8

/** One entry per service with all its offers: your plan first, then free, then streaming, then paid. */
private fun List<Availability>.byService(): List<List<Availability>> =
    sortedBy {
        when (it.kind) {
            Kind.STREAM -> if (it.inMyPlan) 0 else 2
            Kind.FREE, Kind.ADS -> 1
            Kind.RENT -> 3
            Kind.BUY -> 4
        }
    }.groupBy { it.providerName }.values.toList()

private fun List<Availability>.price(): String {
    val a = first()
    fun of(kind: Kind) = firstOrNull { it.kind == kind }?.let { o -> o.priceInr?.let { " ₹$it" }.orEmpty() }
    val rent = of(Kind.RENT); val buy = of(Kind.BUY)
    return when (a.kind) {
        Kind.STREAM -> if (a.inMyPlan) "In your plan" else "Needs a subscription"
        Kind.FREE -> "Free"
        Kind.ADS -> "Free with ads"
        else -> listOfNotNull(rent?.let { "Rent$it" }, buy?.let { if (rent == null) "Buy$it" else "buy$it" }).joinToString(" or ")
    }
}

/** "French series from 2021, 3 seasons, rated UA 16+, 7.5 on IMDb. Crime and drama." */
private fun TitleDetails.facts(type: MediaType): String {
    val film = type == MediaType.MOVIE
    val noun = if (film) "film" else "series"
    val what = (language?.let { "$it $noun" } ?: noun.replaceFirstChar { it.uppercase() }) + year?.let { " from $it" }.orEmpty()
    val last = nextEpisodes.lastOrNull()
    return listOfNotNull(
        what,
        runtimeMin?.takeIf { film }?.let(::durationText),
        seasons?.takeIf { !film }?.let { if (it == 1) "1 season" else "$it seasons" },
        ageRating?.takeIf { it.isNotBlank() }?.let { "rated $it" },
        score?.let { it.substringAfterLast(' ') + if (it.startsWith("IMDb")) " on IMDb" else " out of 10" },
    ).joinToString(", ") + "." +
        (if (genres.isEmpty()) "" else " ${genres.inWords().lowercase().replaceFirstChar { it.uppercase() }}.") +
        (if (last == null || film) "" else " Season ${last.season} has ${nextEpisodes.size} episodes, up to “${last.name}”.")
}

private fun TitleDetails.credits(): String {
    val (directors, actors) = cast.partition { it.role == "Director" }
    return listOfNotNull(
        actors.map { it.name }.takeIf { it.isNotEmpty() }?.let { "With ${it.inWords()}." },
        directors.map { it.name }.takeIf { it.isNotEmpty() }?.let { "Directed by ${it.inWords()}." },
    ).joinToString(" ")
}

private fun List<String>.inWords(): String = if (size < 2) joinToString() else dropLast(1).joinToString() + " and " + last()

// ---- the poster both pages share ----

/** A way to watch: a picture (or the service's colour), a name and what it costs or is about. */
private class Way(val name: String, val detail: String, val picture: String?, val color: Color? = null, val act: () -> Unit)

private class Button(val text: String, val glyph: String? = null, val on: Boolean = false, val act: () -> Unit)

/** [wide] fills the picture; a [poster] is shown whole; [banner] only lends its colour. */
private data class TitleArt(val wide: String? = null, val poster: String? = null, val banner: String? = null)

private class Page(
    val name: String,
    val facts: String,
    val buttons: List<Button>,
    val synopsis: String = "",
    val credits: String = "",
    val progress: Float? = null,
    val art: TitleArt = TitleArt(),
    val ways: List<List<Way>> = emptyList(),
    val rows: Int = ways.size.coerceAtLeast(1),
    /** Said in place of [ways]. */
    val nowhere: String = "",
    val note: String = "",
)

@Composable
private fun TitlePoster(page: Page, active: Boolean, back: () -> Unit) = with(page) {
    // The first row and the buttons come first, so rows that load later never shift focus.
    val first = ways.firstOrNull().orEmpty()
    val later = ways.drop(1).flatten()
    val acts = first.map { it.act } + buttons.map { it.act } + later.map { it.act }
    val focus = rememberFocusScreen(acts.size, active = active)
    focus.onClick = { i -> acts.getOrNull(i)?.invoke() }
    focus.onOtherKey = { e ->
        val ours = e.keyCode == KeyEvent.KEYCODE_BACK
        if (ours && e.action == KeyEvent.ACTION_UP) back()
        ours
    }

    val scale = LocalTypeScale.current
    val rowH = (72 * scale).dp.coerceAtLeast(72.dp) + 32.dp
    val pictureBottom = WAYS_BOTTOM - (rowH + ROW_GAP) * rows - ROW_GAP
    val picture = rememberPicture(art)
    val pictureAt = if (art.wide != null) Rect(PICTURE_LEFT, 0f, Swiss.CANVAS_W, pictureBottom.value)
    else Rect(Swiss.CANVAS_W - pictureBottom.value * 2 / 3, 0f, Swiss.CANVAS_W, pictureBottom.value)
    val textW = when {
        art.wide != null || synopsis.isEmpty() -> TEXT_W
        art.poster != null -> Swiss.span(8)
        else -> Swiss.span(12)
    }

    Box(Modifier.fillMaxSize()) {
        Stage(Scene(picture?.paper ?: Swiss.Ground, picture?.image), Edge.RIGHT, pictureAt)
        Column(
            Modifier.padding(start = Swiss.MARGIN_X.dp, top = Swiss.MARGIN_Y.dp).size(textW, pictureBottom - Swiss.MARGIN_Y.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            val long = name.length > LONG_NAME
            key(textW) { PosterTitle(name, textW, maxLines = if (long) 3 else 2, largest = if (!long) 176 else if (scale > 1.1f) 88 else 102) }
            val readW = Modifier.width(minOf(textW, READ_W))
            if (facts.isNotEmpty()) Line(0) { T(facts, SwissType.Name, readW, maxLines = 3) }
            if (progress != null) ProgressBar(progress, Modifier.width(Swiss.span(4)))
            if (synopsis.isNotEmpty()) Line(1, Modifier.weight(1f, fill = false)) { T(synopsis, SwissType.Text, readW) }
            if (credits.isNotEmpty()) Line(2) { T(credits, SwissType.Text, readW, Swiss.Muted, maxLines = 2) }
        }
        if (nowhere.isNotEmpty()) Line(3, Modifier.offset(Swiss.MARGIN_X.dp, pictureBottom + ROW_GAP)) { T(nowhere, SwissType.Row, maxLines = 1) }
        Column(Modifier.offset(Swiss.MARGIN_X.dp, pictureBottom + ROW_GAP), verticalArrangement = Arrangement.spacedBy(ROW_GAP)) {
            var i = 0
            for ((r, row) in ways.withIndex()) Row(horizontalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp)) {
                for (w in row) {
                    val index = if (r == 0) i else i + buttons.size
                    WayButton(focus, index, w, if (row.size > 3) Swiss.span(3) else Swiss.span(4), rowH, order = i + 3)
                    i++
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().offset(y = BUTTONS_TOP).padding(start = (Swiss.MARGIN_X - 22).dp, end = Swiss.MARGIN_X.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((k, b) in buttons.withIndex()) TextButton(focus, first.size + k, b.text, glyph = b.glyph, on = b.on)
            T(note, SwissType.Small, Modifier.weight(1f).padding(start = 24.dp), Swiss.Muted, maxLines = 1, align = TextAlign.End)
        }
    }
}

private val TEXT_W = 836.dp
private val READ_W = 1000.dp
private const val PICTURE_LEFT = 972f
private val WAYS_BOTTOM = 972.dp
private val ROW_GAP = 18.dp
private val BUTTONS_TOP = 978.dp
private const val LONG_NAME = 28

@Composable
private fun Line(order: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val up = rememberArrival(Unit, delay = order * Motion.STAGGER * 2)
    Box(modifier.dealt({ up.value }, dy = 90f)) { content() }
}

@Composable
private fun WayButton(focus: FocusScreenState, index: Int, way: Way, width: Dp, height: Dp, order: Int) {
    val ink = rememberFocusInk(focus, index)
    Line(order) {
        Row(
            Modifier.size(width, height).inkBlock(focus, index, rest = Swiss.Shade).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val box = Modifier.size(128.dp, 72.dp).clip(TileShape)
            if (way.picture != null) Art(way.picture, TILE_ART_W, TILE_ART_H, box)
            else if (way.color != null) Box(box.background(way.color), contentAlignment = Alignment.Center) { Glyph("play", 36.dp) }
            Column(Modifier.weight(1f)) {
                TDraw(way.name, SwissType.Name, ink.ink, maxLines = 1)
                TDraw(way.detail, SwissType.Small, ink.muted, maxLines = 1)
            }
        }
    }
}

private class Picture(val image: ImageBitmap?, val paper: Color?)

/** The title's art and the paper colour taken from it; null until it has loaded. */
@Composable
private fun rememberPicture(art: TitleArt): Picture? {
    val context = LocalContext.current
    val apps = LocalAppArt.current
    val picture by produceState<Picture?>(null, art) {
        val url = art.wide ?: art.poster
        val bitmap = if (url != null) {
            val request = ImageRequest.Builder(context).data(url).size(ART_W, ART_H).allowHardware(false).build()
            (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
        } else {
            art.banner?.let { b -> withContext(Dispatchers.IO) { apps?.banner(b.removePrefix("banner:"), TILE_ART_W, TILE_ART_H) } }
        }
        value = bitmap?.let { withContext(Dispatchers.Default) { Picture(if (url != null) it.asImageBitmap() else null, ArtColor.of(it)) } }
    }
    return picture
}

private const val ART_W = 1280
private const val ART_H = 720
