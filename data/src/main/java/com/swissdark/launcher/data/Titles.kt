package com.swissdark.launcher.data

import android.util.LruCache
import com.swissdark.launcher.domain.AppId
import com.swissdark.launcher.domain.AppLauncher
import com.swissdark.launcher.domain.Availability
import com.swissdark.launcher.domain.Kind
import com.swissdark.launcher.domain.LaunchResult
import com.swissdark.launcher.domain.LauncherSettings
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.Person
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.RefreshReason
import com.swissdark.launcher.domain.SearchEngine
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleDetails
import com.swissdark.launcher.domain.TitleRef
import com.swissdark.launcher.domain.TitleRepository
import com.swissdark.launcher.platform.tv.LaunchAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean

private const val DAY = 86_400_000L

/** Titles from search/trending kept for the local index (Room and memory). */
internal const val SEEN_CAP = 1_500

/** Marks it in the plan when its service is ticked in Settings, and points it at the installed package. */
fun Availability.withPlan(s: LauncherSettings): Availability {
    val key = Providers.byTmdb(providerId)?.key ?: Providers.all.firstOrNull { it.name == providerName }?.key
    // Cached details may name a package the service no longer uses.
    val pkg = packageName?.let { Providers.resolve(it) }
        ?: Providers.byTmdb(providerId)?.let { with(Providers) { it.installedPackage } }
    return copy(inMyPlan = key != null && key in s.myServices, packageName = pkg)
}

/** The first one that plays without paying more. */
fun List<Availability>.onMyServices(): Availability? =
    firstOrNull { it.inMyPlan && it.kind == Kind.STREAM } ?: firstOrNull { it.kind == Kind.FREE || it.kind == Kind.ADS }

@Serializable
private data class HitDto(
    val t: String, val id: Int, val name: String, val poster: String?, val backdrop: String?,
    val meta: String, val kids: Boolean, val pop: Double,
    val person: Boolean = false, val role: String = "", val dept: String = "", val known: Int = 0,
)

private fun SearchHit.toDto(): HitDto? = when (this) {
    is SearchHit.Title -> HitDto(ref.type.name, ref.tmdbId, ref.name, posterUrl, backdropUrl, meta, kidsSafe, popularity)
    is SearchHit.PersonHit -> HitDto("P", person.id, person.name, null, null, "", false, 0.0, true, person.role, person.department, person.knownFor)
    else -> null
}

private fun HitDto.toHit(): SearchHit = if (person) SearchHit.PersonHit(Person(id, name, role, dept, known))
else SearchHit.Title(TitleRef(id, MediaType.valueOf(t), name), poster?.let(OmdbParse::encode), backdrop, meta, null, kids, pop)

class SearchEngineImpl(
    private val scope: CoroutineScope,
    private val dao: LauncherDao,
    private val tmdb: TitleSources,
    private val apps: AppsRepositoryImpl,
    private val settings: SettingsStore,
) : SearchEngine {
    private val json = Json { ignoreUnknownKeys = true }
    private val listSer = ListSerializer(HitDto.serializer())
    @Volatile private var index = LocalIndex.EMPTY
    private val providerCache = LruCache<String, List<Availability>>(400)
    private val providerGate = Semaphore(6)

    private val indexWorker = Dispatchers.Default.limitedParallelism(1)
    private val rebuildQueued = AtomicBoolean(false)

    /** Oldest first, at most [SEEN_CAP]; read from Room once. Touched only on [indexWorker]. */
    private var seenTitles: LinkedHashMap<String, SearchHit.Title>? = null

    init {
        scope.launch {
            combine(apps.apps, settings.settings.map { it.hidden }.distinctUntilChanged()) { a, h -> a to h }
                .distinctUntilChanged()
                .collect { rebuildIndex() }
        }
    }

    /** A burst of calls makes one rebuild. */
    fun rebuildIndex() {
        if (!rebuildQueued.compareAndSet(false, true)) return
        scope.launch(indexWorker) {
            rebuildQueued.set(false) // changes after this point queue another rebuild
            val recent = dao.searchesNow().map { SearchHit.Recent(it.query, it.kind) }
            index = LocalIndex.build(apps.visible(), recent, titles = seen().values.reversed())
        }
    }

    private suspend fun seen(): LinkedHashMap<String, SearchHit.Title> = seenTitles ?: LinkedHashMap<String, SearchHit.Title>().also { m ->
        for (r in dao.seen().asReversed()) {
            val t = runCatching { json.decodeFromString(HitDto.serializer(), r.json).toHit() as? SearchHit.Title }.getOrNull() ?: continue
            m[t.key] = t
        }
        seenTitles = m
    }

    override fun local(query: String): List<SearchHit> = index.lookup(query)

    override val titleSource: String get() = tmdb.label

    /** Collect with collectLatest: the delay makes it wait for a pause in typing. */
    override fun remote(query: String): Flow<List<SearchHit>> = flow {
        val q = LocalIndex.normalize(query)
        if (q.length < 2) return@flow
        delay(150)
        val key = q + tmdb.cacheTag()
        cached(key)?.let { emit(it); return@flow }
        val hits = tmdb.searchMulti(query)
        emit(hits)
        cache(key, hits)
        remember(hits.filterIsInstance<SearchHit.Title>())
    }.flowOn(Dispatchers.Default)

    /** The list kept under [key] in the last 24 hours. */
    private suspend fun cached(key: String): List<SearchHit>? =
        dao.query(key, System.currentTimeMillis() - DAY)?.let { row -> json.decodeFromString(listSer, row.json).map { it.toHit() } }

    private suspend fun cache(key: String, hits: List<SearchHit>) =
        dao.putQuery(QueryRow(key, json.encodeToString(listSer, hits.mapNotNull { it.toDto() }), System.currentTimeMillis()))

    private suspend fun remember(titles: List<SearchHit.Title>) {
        if (titles.isEmpty()) return
        val now = System.currentTimeMillis()
        dao.putSeen(titles.mapNotNull { t -> t.toDto()?.let { SeenRow(t.key, t.ref.name, json.encodeToString(HitDto.serializer(), it), now) } })
        withContext(indexWorker) {
            val m = seen()
            val before = m.size
            var changed = false
            for (t in titles) {
                val old = m.remove(t.key) // so that it goes in last again
                m[t.key] = t
                if (old == null || old.ref.name != t.ref.name) changed = true
            }
            while (m.size > SEEN_CAP) {
                m.remove(m.keys.first())
                changed = true
            }
            if (changed || m.size != before) rebuildIndex()
        }
    }

    override fun recent(): Flow<List<SearchHit.Recent>> = dao.searches().map { rows ->
        rows.distinctBy { it.query.lowercase() }.map { SearchHit.Recent(it.query, it.kind) }
    }

    override fun remember(query: String, kind: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        scope.launch {
            dao.deleteSearch(q)
            dao.putSearch(SearchRow(q, kind, System.currentTimeMillis()))
            dao.trimSearches()
            rebuildIndex()
        }
    }

    override fun forget(query: String) {
        scope.launch { dao.deleteSearch(query); rebuildIndex() }
    }

    override suspend fun trending(daily: Boolean): List<SearchHit.Title> = withContext(Dispatchers.Default) {
        val key = (if (daily) "~trending/day" else "~trending/week") + tmdb.cacheTag()
        cached(key)?.filterIsInstance<SearchHit.Title>() ?: tmdb.trending(daily).also {
            cache(key, it)
            remember(it)
        }
    }

    override suspend fun byGenre(genre: String): List<SearchHit> = cachedList("~genre/$genre" + tmdb.cacheTag()) { tmdb.discover(genre) }

    override suspend fun byPerson(personId: Int): List<SearchHit> = cachedList("~person/$personId") { tmdb.personCredits(personId) }

    private suspend fun cachedList(key: String, fetch: suspend () -> List<SearchHit>): List<SearchHit> = withContext(Dispatchers.Default) {
        cached(key) ?: fetch().also { cache(key, it) }
    }

    override suspend fun availability(hits: List<SearchHit.Title>): List<SearchHit.Title> = coroutineScope {
        val s = settings.settings.value
        hits.map { h ->
            async {
                val list = providerCache.get(h.key) ?: try {
                    providerGate.withPermit { tmdb.providers(h.ref) }.also { providerCache.put(h.key, it) }
                } catch (_: Exception) {
                    null
                }
                h.copy(availability = list?.map { it.withPlan(s) } ?: h.availability)
            }
        }.awaitAll()
    }
}

class TitleRepositoryImpl(
    private val scope: CoroutineScope,
    private val dao: LauncherDao,
    private val tmdb: TitleSources,
    private val settings: SettingsStore,
    private val onHistoryChanged: () -> Unit,
) : TitleRepository {
    private val json = Json { ignoreUnknownKeys = true }

    private fun key(ref: TitleRef) = ref.type.name + ":" + ref.tmdbId

    /** Where to watch changes often, so a copy older than a day is only for when the network fails. */
    override suspend fun details(ref: TitleRef): TitleDetails? = withContext(Dispatchers.Default) {
        val key = key(ref)
        val row = dao.title(key)
        val now = System.currentTimeMillis()
        val cached = row?.let { runCatching { json.decodeFromString(TitleDetails.serializer(), it.json) }.getOrNull() }
        val fresh = if (cached == null || now - row.fetchedAt > DAY) {
            try {
                tmdb.details(ref).also { dao.putTitle(TitleRow(key, it.ref.name, json.encodeToString(TitleDetails.serializer(), it), now)) }
            } catch (_: Exception) {
                cached
            }
        } else cached
        val s = settings.settings.value
        fresh?.copy(availability = fresh.availability.map { it.withPlan(s) })
    }

    override fun saveForLater(details: TitleDetails) {
        val pkg = details.availability.onMyServices()?.packageName ?: details.availability.firstOrNull()?.packageName ?: WatchedStore.YOUTUBE
        putHistory(details.ref, AppId("$pkg/"), details.backdropUrl, savedForLater = true)
    }

    override fun recordOpened(ref: TitleRef, service: AppId, artUrl: String?) = putHistory(ref, service, artUrl, savedForLater = false)

    private fun putHistory(ref: TitleRef, service: AppId, artUrl: String?, savedForLater: Boolean) {
        scope.launch {
            dao.putHistory(
                HistoryRow(
                    key(ref), ref.tmdbId, ref.type.name, ref.name,
                    service.packageName, service.component, artUrl, System.currentTimeMillis(), savedForLater,
                ),
            )
            onHistoryChanged()
        }
    }

    suspend fun expire() {
        val now = System.currentTimeMillis()
        dao.expireTitles(now - 30 * DAY)
        dao.expireQueries(now - 30 * DAY)
        dao.expireTypedQueries(now - 2 * DAY)
        dao.trimSeen(SEEN_CAP)
    }
}

/** A title opens by deep link when there is one, else through the app's search, else the app opens on its home. */
class AppLauncherImpl(
    private val scope: CoroutineScope,
    private val launch: LaunchAdapter,
    private val habits: HabitStore,
    private val settings: SettingsStore,
    private val apps: AppsRepositoryImpl,
    private val onLaunched: (RefreshReason) -> Unit,
) : AppLauncher {
    override fun launch(app: AppId): LaunchResult {
        // The old JioCinema app only points to the app it moved to: open that one.
        val to = Providers.resolve(app.packageName)
        val ok = (to != app.packageName && launch.launchPackage(to)) ||
            launch.launchComponent(app.component) || launch.launchPackage(app.packageName)
        if (!ok) return LaunchResult.Failed("Couldn’t open ${name(app.packageName)}. Check that it is still installed.")
        scope.launch(Dispatchers.Default) {
            habits.record(to, System.currentTimeMillis())
            habits.save()
        }
        return LaunchResult.Ok
    }

    private fun name(pkg: String): String =
        apps.apps.value.firstOrNull { it.id.packageName == pkg }?.label ?: Providers.byPackage(pkg)?.name ?: "the app"

    /** True when [pkg] really runs the search it is handed, rather than just opening on its home. */
    fun opensTitles(pkg: String): Boolean {
        if (pkg in HOME_ONLY) return false
        settings.settings.value.searchIntentApps[pkg]?.let { return it }
        val ok = launch.acceptsSearch(pkg)
        settings.update { it.copy(searchIntentApps = it.searchIntentApps + (pkg to ok)) }
        return ok
    }

    /** Opens the [WatchedStore.PREFIX] links that continue-watching cards carry. */
    var watchedOpener: ((String) -> Boolean)? = null

    override fun openTitle(title: TitleRef, service: AppId?, intentUri: String?): LaunchResult {
        if (intentUri != null && intentUri.startsWith(WatchedStore.PREFIX)) {
            if (watchedOpener?.invoke(intentUri) == true) return LaunchResult.Ok
        } else if (intentUri != null && launch.openUri(intentUri, service?.packageName)) return LaunchResult.Ok
        val pkg = service?.packageName ?: return LaunchResult.Failed("There is no app to open this with.")
        if (opensTitles(pkg) && launch.search(pkg, title.name)) return LaunchResult.Ok
        val app = apps.apps.value.firstOrNull { it.id.packageName == pkg }
        val ok = (app != null && launch.launchComponent(app.id.component)) || launch.launchPackage(pkg)
        return if (ok) LaunchResult.OpenedAppHome else LaunchResult.Failed("Couldn’t open ${name(pkg)}. Check that it is still installed.")
    }

    override fun openTrailer(youtubeKey: String): LaunchResult =
        if (launch.youtube(youtubeKey)) LaunchResult.Ok else LaunchResult.Failed("Couldn’t open YouTube. Check that it is installed.")

    override fun openSystemSettings(): LaunchResult =
        if (launch.systemSettings()) LaunchResult.Ok else LaunchResult.Failed("Couldn’t open the TV’s settings. Use the settings button on the remote.")

    private companion object {
        /** On this TV these accept search intents but open on their home screen. */
        val HOME_ONLY = setOf(
            "com.netflix.ninja", "com.amazon.amazonvideo.livingroom", "in.startv.hotstar", "com.jio.media.stb.ondemand",
        )
    }
}
