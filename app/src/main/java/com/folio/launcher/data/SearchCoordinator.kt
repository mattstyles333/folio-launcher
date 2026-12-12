package com.folio.launcher.data

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates Search routing, OpenRouter/Jev key status, connection warming, cache invalidation,
 * and Bing quote fitting off [HomeViewModel].
 */
internal class SearchCoordinator(
    private val app: Context,
    private val scope: CoroutineScope,
    private val prefsStore: PrefsStore,
    private val usageStore: UsageStore,
    private val appsRepo: AppRepository,
    private val launchesNow: () -> Map<String, List<Long>>,
    private val aiLabelNow: () -> String,
    private val brainState: () -> Pair<BrainStatus?, BrainStatus?>,
    private val updateBrain: (brain: BrainStatus?, pasted: BrainStatus?) -> Unit,
    private val openAi: (Context, String) -> Unit,
) {
    private val searchQuery = MutableStateFlow("")
    private val _searchHint = MutableStateFlow(SearchHint())
    val searchHint: StateFlow<SearchHint> = _searchHint.asStateFlow()

    private val searchCache = SearchCache(scope)
    private var jevWarmedAt: Long? = null
    private var jevPausedUntil = 0L
    private var keyCheck: Job? = null

    fun start() {
        scope.launch { searchQuery.collectLatest(::think) }
        scope.launch(Dispatchers.Default) {
            appsRepo.apps.collect {
                Ranking.prepareSearch(it)
                searchCache.appsChanged(it)
            }
        }
    }

    fun onSearchQuery(query: String) {
        searchQuery.value = query.trim()
    }

    fun onSearchOpened() {
        scope.launch {
            val key = prefsStore.data.first().openRouterKey
            val now = SystemClock.elapsedRealtime()
            if (!jevMayAsk(key) || !SearchBrain.warmDue(now, jevWarmedAt)) return@launch
            jevWarmedAt = now
            OpenRouter(key).warm()
        }
    }

    private suspend fun think(query: String) {
        val local = LocalAnswer.evaluate(query)
        if (local != null) {
            _searchHint.value = SearchHint(query = query, route = SearchRoute.Answer, answer = local)
            return
        }
        _searchHint.value = SearchHint(query = query)
        val key = prefsStore.data.first().openRouterKey
        if (!jevMayAsk(key)) return
        if (query.length < SearchBrain.MIN_CHARS) return
        val apps = appsRepo.apps.value
        val offer = withContext(Dispatchers.Default) {
            if (!SearchBrain.worthAsking(query, apps)) return@withContext null
            searchCache.offer(apps, launchesNow())
        } ?: return
        val known = searchCache.answers(key, offer, query)
        if (known == null) delay(SearchBrain.PAUSE_MS)
        val asked = known ?: searchCache.ask(key, offer, query) {
            val router = OpenRouter(key)
            router.decide(SearchBrain.state(query), offer.questions).also { noteJevStatus(key, router) }
        }
        val answers = asked.await() ?: return
        val route = when (val picked = SearchBrain.route(query, answers)) {
            SearchRoute.Ask -> if (aiLabelNow().isEmpty()) SearchRoute.Web else picked
            else -> picked
        } ?: return
        when (route) {
            is SearchRoute.App -> {
                val app = offer.options[route.name] ?: return
                _searchHint.value = SearchHint(query, route, app = app)
            }
            SearchRoute.Answer -> {
                val written = searchCache.line(key, query)
                if (written?.isCompleted != true) _searchHint.value = SearchHint(query, route, answering = true)
                if (written == null && known != null) delay(SearchBrain.PAUSE_MS)
                val writing = written ?: searchCache.write(key, query) {
                    val router = OpenRouter(key)
                    router.write(SearchBrain.ANSWER_SYSTEM, query).also { noteJevStatus(key, router) }
                        ?.let { SearchBrain.cleanAnswer(it).orEmpty() }
                }
                val line = writing.await()
                _searchHint.value = if (!line.isNullOrEmpty()) {
                    SearchHint(query, route, answer = line)
                } else {
                    SearchHint(query, SearchRoute.Web)
                }
            }
            else -> _searchHint.value = SearchHint(query, route)
        }
    }

    fun follow(host: Context, route: SearchRoute, query: String) {
        when (route) {
            is SearchRoute.App -> Unit
            SearchRoute.Web -> openWeb(host, query)
            SearchRoute.Answer, SearchRoute.Ask ->
                if (aiLabelNow().isNotEmpty()) openAi(host, query) else openWeb(host, query)
            is SearchRoute.Music -> if (Spotify.search(host, route.term)) {
                scope.launch { usageStore.record(Spotify.PACKAGE) }
            }
        }
    }

    private fun openWeb(host: Context, query: String) {
        if (GoogleSearch.search(host, query)) {
            scope.launch { usageStore.record(GoogleSearch.PACKAGE) }
        }
    }

    suspend fun fitQuote(shot: WallpaperRepository.BingShot, salt: Int): Int? {
        val key = prefsStore.data.first().openRouterKey
        if (!jevMayAsk(key)) return null
        val quotes = QuoteBank.load(app)
        val shortlist = QuoteFit.shortlist(quotes.size, QuoteBank.todayIndex(), salt)
        val (photo, questions) = QuoteFit.request(QuoteFit.describe(shot.caption, shot.credit), quotes, shortlist)
        val router = OpenRouter(key)
        val answers = router.decide(photo, questions)
        noteJevStatus(key, router)
        return answers?.let { QuoteFit.pick(it, shortlist) }
    }

    private fun jevMayAsk(key: String): Boolean {
        val (brain, _) = brainState()
        return key.isNotEmpty() && brain != BrainStatus.Rejected && brain != BrainStatus.NoCredit &&
            SystemClock.elapsedRealtime() >= jevPausedUntil
    }

    private suspend fun noteJevStatus(key: String, router: OpenRouter) {
        val httpStatus = router.lastStatus
        if (httpStatus == OpenRouter.RATE_LIMITED) jevPausedUntil = SystemClock.elapsedRealtime() + JEV_PAUSE_MS
        val status = OpenRouter.keyStatus(httpStatus, overLimit = router.lastOverLimit) ?: return
        val (_, pasted) = brainState()
        if (pasted == BrainStatus.Checking || prefsStore.data.first().openRouterKey != key) return
        updateBrain(status, null)
    }

    fun setOpenRouterKey(text: String): Boolean {
        val key = text.trim()
        if (!OpenRouter.looksLikeKey(key)) return false
        val (brain, _) = brainState()
        updateBrain(brain, BrainStatus.Checking)
        keyCheck?.cancel()
        keyCheck = scope.launch {
            val checked = OpenRouter(key).check()
            val (currentBrain, _) = brainState()
            val save = checked != false
            if (save) {
                prefsStore.update { it.copy(openRouterKey = key) }
                jevPausedUntil = 0L
            }
            when (checked) {
                false -> updateBrain(currentBrain, BrainStatus.Rejected)
                true -> updateBrain(BrainStatus.Ready, null)
                null -> updateBrain(BrainStatus.Unverified, null)
            }
        }
        return true
    }

    fun retryOpenRouterKey() {
        val (brain, pasted) = brainState()
        if (brain == BrainStatus.NoCredit) updateBrain(null, pasted)
    }

    fun clearOpenRouterKey() {
        keyCheck?.cancel()
        updateBrain(null, null)
        _searchHint.value = SearchHint()
        searchCache.clear()
        scope.launch { prefsStore.update { it.copy(openRouterKey = "") } }
    }

    companion object {
        private const val JEV_PAUSE_MS = 60_000L
    }
}
