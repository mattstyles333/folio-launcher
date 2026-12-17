package com.folio.launcher.data

import android.content.Context
import com.folio.launcher.HomeViewModel.ExtraState
import com.folio.launcher.telemetry.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates Ask's OpenCode send and the AI/app choices off [com.folio.launcher.HomeViewModel].
 */
internal class AskCoordinator(
    private val scope: CoroutineScope,
    private val prefsStore: PrefsStore,
    private val appsRepo: AppRepository,
    private val usageStore: UsageStore,
    private val extra: MutableStateFlow<ExtraState>,
    private val openCode: OpenCodeCoordinator,
    private val openCodeLinkNow: () -> OpenCodeLink?,
    private val aiPackageNow: () -> String,
) {
    /**
     * An Ask press on its way (brief folio-9): set synchronously at the press and cleared in the
     * launched job's `finally`, so a second fast press is refused instead of queueing a second
     * session. No lock: the press is on the main thread.
     */
    private var askInFlight = false

    /** Minted once per opening of the Ask overlay, never reused by this process (brief folio-9c). */
    private var askTokenSeq = 0L

    fun cycleAi() {
        scope.launch {
            val installed = AiApps.installed(appsRepo.apps.value)
            prefsStore.update { prefs ->
                prefs.copy(aiPackage = AiApps.cyclePackage(prefs.aiPackage, installed))
            }
        }
    }

    /** Hand [prompt] to the chosen AI app. */
    fun openAi(host: Context, prompt: String) {
        val packages = appsRepo.apps.value.map { it.packageName }.toSet()
        // state.aiPackage is the resolved app's package, so this lands on the same app the UI shows.
        val kind = AiApps.resolve(aiPackageNow(), AiApps.installedFrom(packages)) ?: return
        val pkg = AiApps.matchedPackage(kind, packages) ?: return
        if (AiApps.open(host, kind, prompt, pkg) && !appsRepo.isPaused(pkg)) {
            scope.launch { usageStore.record(pkg) }
        }
    }

    /**
     * Ask's Send with OpenCode chosen (brief folio-9b): one new session in [project], then the typed
     * text as its first message. The press carries the ticket the chips were drawn from — the board's
     * server pair and the overlay's open token — and nothing goes out unless that pair is still the
     * saved one, OpenCode is still the chosen app, the directory is still offered, and the ticket is
     * still the current one. [text] is passed straight to the client and kept nowhere: not in the
     * state, a log or an event.
     */
    fun askOpenCode(text: String, project: String, ticket: Long, openToken: Long) {
        val typed = text.trim()
        if (typed.isEmpty() || project.isEmpty() || askInFlight) return
        // A session has started from *this* overlay: nothing else is sent until it closes. Another
        // overlay's press is its own (brief folio-9c note 5).
        val shown = extra.value.askOutcome
        if (shown != null && shown.token == openToken && shown.start is AskStart.Started) return
        askInFlight = true
        scope.launch {
            var outcome: AskStart = AskStart.NotSet
            try {
                val prefs = prefsStore.data.first()
                val pair = extra.value.openCodePair
                val packages = appsRepo.apps.value.mapTo(HashSet()) { it.packageName }
                val chosen = AiApps.resolve(prefs.aiPackage, AiApps.installedFrom(packages))
                val offered = extra.value.openCode?.projects?.any { it.directory == project } == true
                // The chips belong to one board on one server: anything else and nothing is sent.
                val fresh = pair != null && ticket == extra.value.openCodeTicket &&
                    pair.first == prefs.openCodeUrl && pair.second == prefs.openCodePassword &&
                    chosen == AiKind.OpenCode && offered
                when {
                    // The board is held through a failed poll, so the link says whether it is live
                    // (brief folio-9c note 1): nothing is sent to a server that isn't answering.
                    openCodeLinkNow() != OpenCodeLink.Ok -> outcome = AskStart.Unreachable
                    !fresh -> outcome = AskStart.Changed
                    else -> {
                        extra.update { it.copy(askSending = true, askOutcome = null) }
                        val client = openCode.clientFor(pair.first, pair.second)
                        outcome = client.ask(project, typed)
                        when (outcome) {
                            // The poll's own 401, but only for the server this press was made to:
                            // a pair saved in the meantime has its own poll and its own answer.
                            AskStart.Unauthorized -> {
                                val latest = prefsStore.data.first()
                                if (latest.openCodeUrl == pair.first && latest.openCodePassword == pair.second) {
                                    openCode.stopOpenCodePoll()
                                    // The cached board is this server's, and it is refused: same
                                    // invalidation as the poll's own 401 (brief fl-1b).
                                    openCode.dropStoredBoard()
                                    extra.update {
                                        it.copy(
                                            openCodeLink = OpenCodeLink.Unauthorized,
                                            openCode = null,
                                            openCodeReadAtMs = 0L,
                                            openCodePair = null,
                                            openCodeTicket = it.openCodeTicket + 1,
                                        )
                                    }
                                }
                            }
                            // The poll's own next tick re-reads the roots: no read of our own, no
                            // second auth path (brief folio-9b note 8).
                            is AskStart.Started -> client.refreshBoard()
                            else -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A throw is no answer: never a second POST, and the user is told to check the rail.
                outcome = AskStart.Unknown
            } finally {
                askInFlight = false
                extra.update { it.copy(askSending = false, askOutcome = AskOutcome(openToken, outcome)) }
                noteAsk(outcome)
            }
        }
    }

    /** The overlay has shown (or the user closed it): the last press's outcome is forgotten. */
    fun clearAskResult() {
        extra.update { it.copy(askOutcome = null) }
    }

    /**
     * A fresh token for one opening of the Ask overlay (brief folio-9c note 5): minted here, so an
     * Activity re-creation never hands out a number an earlier overlay already used.
     */
    fun mintAskToken(): Long = ++askTokenSeq

    /** `opencode.ask`: the result and, for a status outcome, the status — never the text or a project. */
    private fun noteAsk(outcome: AskStart) {
        val result = when (outcome) {
            is AskStart.Started -> "started"
            is AskStart.EmptyRefused -> "empty_refused"
            is AskStart.EmptyNotSent -> "empty_not_sent"
            is AskStart.EmptyLost -> "empty_lost"
            is AskStart.Refused -> "refused"
            AskStart.Unknown -> "unknown"
            AskStart.Unreachable -> "unreachable"
            AskStart.Unauthorized -> "unauthorized"
            AskStart.Changed -> "changed"
            AskStart.NotSet -> "not_set"
        }
        val status = when (outcome) {
            is AskStart.Refused -> outcome.status
            is AskStart.EmptyRefused -> outcome.status
            else -> null
        }
        val attrs = buildMap<String, Any> {
            put("result", result)
            // Every status outcome carries it, a 401 included (brief folio-9c note 4).
            status?.let { put("http_status", it) }
            if (outcome is AskStart.Unauthorized) put("http_status", 401)
        }
        if (outcome is AskStart.Started) Telemetry.event("opencode.ask", attrs)
        else Telemetry.warn("opencode.ask", null, attrs)
    }

    fun openGoogleSearch(host: Context) {
        if (GoogleSearch.open(host)) {
            scope.launch { usageStore.record(GoogleSearch.PACKAGE) }
        }
    }
}
