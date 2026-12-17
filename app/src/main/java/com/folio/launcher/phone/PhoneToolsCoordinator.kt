package com.folio.launcher.phone

import android.content.pm.PackageManager
import com.folio.launcher.BuildConfig
import com.folio.launcher.FolioApp
import com.folio.launcher.data.OpenCodeClient
import com.folio.launcher.data.PhoneToolRow
import com.folio.launcher.data.PhoneToolsState
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.data.SessionRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Owns the client-MCP sockets off [com.folio.launcher.HomeViewModel] (pattern: SearchCoordinator):
 * one [PhoneLink] per live Ask project directory, only while the master switch is on, at least one
 * tool is left on and permitted, and the OpenCode poll is live. Links are opened and closed on
 * the ViewModel's main scope; PhoneLink's OkHttp callbacks only marshal a publish back onto it.
 * Tool lists are computed at call time, so a switched-off or unpermitted tool is never listed or
 * callable from that moment on; only a tool's name and call time are stored, never its content.
 */
internal class PhoneToolsCoordinator(
    private val app: FolioApp,
    private val scope: CoroutineScope,
    private val prefsStore: PrefsStore,
    passHeld: () -> Boolean = { false },
) {
    private val allTools: List<PhoneTool> = PhoneTools.all(app, passHeld)
    private val recordedTools: List<PhoneTool> = allTools.map { RecordingTool(it) }
    private val mcp = PhoneMcp(tools = { usableTools() }, version = BuildConfig.VERSION_NAME)

    /** Mutable state is confined to the main scope; read from the call-time tool lambda too. */
    @Volatile
    private var currentPrefs: Prefs? = null
    private var lastUsableNames: Set<String>? = null
    private var liveClient: OpenCodeClient? = null
    private var liveDirectories: List<String> = emptyList()
    private val links = LinkedHashMap<String, PhoneLink>()

    /** Our own switch writes in flight: a store emission meanwhile mustn't undo them. */
    private var pendingPhoneWrites = 0

    private val _state = MutableStateFlow(buildState(Prefs()))
    val state: StateFlow<PhoneToolsState> = _state.asStateFlow()

    fun start() {
        scope.launch {
            prefsStore.data.collect { prefs -> applyPrefs(prefs, fromStore = true) }
        }
    }

    /**
     * A board read landed with [client] on the saved pair: keep one link per live project
     * directory (at most [SessionRules.MAX_PROJECTS]); a different client closes all and opens fresh.
     */
    fun linkLive(client: OpenCodeClient, directories: List<String>) {
        if (liveClient != null && liveClient !== client) closeAllLinks()
        liveClient = client
        liveDirectories = directories.distinct().take(SessionRules.MAX_PROJECTS)
        reconcile(notifyListChanged = false)
    }

    /** True when phone tools are on and `home_show` is on and permitted (so a refresh can land). */
    fun homeShowUsable(): Boolean {
        val prefs = currentPrefs ?: return false
        return usableNames(prefs).contains(HOME_SHOW)
    }

    /** True when the socket for [directory] is open right now (main-thread callers). */
    fun isConnected(directory: String): Boolean = links[directory]?.connected == true

    /** The OpenCode poll stopped (off screen, no network, 401, forget/clear, server change). */
    fun linkDown() {
        liveClient = null
        liveDirectories = emptyList()
        closeAllLinks()
        publish()
    }

    fun setPhoneTools(on: Boolean) {
        val next = (currentPrefs ?: Prefs()).copy(phoneToolsEnabled = on)
        applyPrefs(next, fromStore = false)
        pendingPhoneWrites++
        scope.launch {
            try {
                runCatching { prefsStore.update { it.copy(phoneToolsEnabled = on) } }
            } finally {
                pendingPhoneWrites--
            }
        }
    }

    fun setPhoneTool(name: String, on: Boolean) {
        if (allTools.none { it.name == name }) return
        val base = currentPrefs ?: Prefs()
        val next = base.copy(
            phoneToolsOff = if (on) base.phoneToolsOff - name else base.phoneToolsOff + name,
        )
        applyPrefs(next, fromStore = false)
        pendingPhoneWrites++
        scope.launch {
            try {
                runCatching {
                    prefsStore.update {
                        it.copy(phoneToolsOff = if (on) it.phoneToolsOff - name else it.phoneToolsOff + name)
                    }
                }
            } finally {
                pendingPhoneWrites--
            }
        }
    }

    /** A permission granted or revoked in system settings: re-read grants and reconcile now. */
    fun refreshPermissions() {
        val prefs = currentPrefs
        if (prefs == null) publish() else applyPrefs(prefs, fromStore = false)
    }

    private fun applyPrefs(prefs: Prefs, fromStore: Boolean) {
        val local = currentPrefs
        val effective = if (fromStore && pendingPhoneWrites > 0 && local != null) {
            prefs.copy(phoneToolsEnabled = local.phoneToolsEnabled, phoneToolsOff = local.phoneToolsOff)
        } else {
            prefs
        }
        val before = lastUsableNames
        currentPrefs = effective
        val after = usableNames(effective)
        lastUsableNames = after
        val changed = before != null && before != after
        reconcile(notifyListChanged = changed)
    }

    private fun usableNames(prefs: Prefs): Set<String> {
        if (!prefs.phoneToolsEnabled) return emptySet()
        return allTools
            .filter { it.name !in prefs.phoneToolsOff && it.needs.all(::granted) }
            .mapTo(HashSet()) { it.name }
    }

    private fun usableTools(): List<PhoneTool> {
        val prefs = currentPrefs ?: return emptyList()
        val names = usableNames(prefs)
        if (names.isEmpty()) return emptyList()
        return recordedTools.filter { it.name in names }
    }

    private fun granted(permission: String): Boolean = try {
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }

    private fun reconcile(notifyListChanged: Boolean) {
        val prefs = currentPrefs
        if (prefs == null) {
            publish()
            return
        }
        val usable = usableNames(prefs)
        val client = liveClient
        val dirs = if (client == null) emptyList() else attachedDirectories(prefs, client)
        val wanted = prefs.phoneToolsEnabled && usable.isNotEmpty() && dirs.isNotEmpty()
        if (!wanted) {
            closeAllLinks()
            publish()
            return
        }
        if (client == null) return
        val keep = dirs.toSet()
        val iterator = links.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in keep) {
                iterator.remove()
                entry.value.close()
            }
        }
        if (notifyListChanged) {
            for (link in links.values) link.notifyListChanged()
        }
        for (dir in dirs) {
            if (links.containsKey(dir)) continue
            if (links.size >= dirs.size) break
            links[dir] = PhoneLink(
                directory = dir,
                client = client,
                mcp = mcp,
                scope = scope,
                onChanged = { scope.launch { publish() } },
                onStopped = { _ -> scope.launch { publish() } },
            )
        }
        publish()
    }

    /**
     * The directories to attach: the home agent's folder first when the home refresh is on and
     * the folder is present, then up to [SessionRules.MAX_PROJECTS] recent project directories;
     * the total cap is therefore five with the home folder and four without it.
     */
    private fun attachedDirectories(prefs: Prefs, client: OpenCodeClient): List<String> {
        val home = client.homeFolder?.takeIf { prefs.homeRefresh && client.homeFolderPresent == true }
        val projects = liveDirectories.distinct().take(SessionRules.MAX_PROJECTS)
            .filter { it != home }
        return if (home == null) {
            projects.take(SessionRules.MAX_PROJECTS)
        } else {
            (listOf(home) + projects).take(SessionRules.MAX_PROJECTS + 1)
        }
    }

    private fun closeAllLinks() {
        if (links.isEmpty()) return
        val current = links.values.toList()
        links.clear()
        for (link in current) link.close()
    }

    private fun buildState(prefs: Prefs): PhoneToolsState {
        val rows = allTools.map { tool ->
            val needs = tool.needs
            PhoneToolRow(
                name = tool.name,
                title = tool.title,
                description = tool.description,
                on = tool.name !in prefs.phoneToolsOff,
                needs = needs,
                granted = needs.all(::granted),
                lastReadAtMs = prefs.phoneToolReads[tool.name],
            )
        }
        return PhoneToolsState(
            on = prefs.phoneToolsEnabled,
            tools = rows,
            connectedLinks = 0,
            linkStatus = null,
        )
    }

    private fun publish() {
        val prefs = currentPrefs ?: Prefs()
        val base = buildState(prefs)
        val connected = links.values.count { it.connected }
        val words = links.values.mapNotNull { it.stopReason?.word }
        val status = when {
            "refused" in words -> "refused"
            "unsupported" in words -> "unsupported"
            else -> null
        }
        _state.value = base.copy(connectedLinks = connected, linkStatus = status)
    }

    /** Only the tool's name and the moment it was called are recorded: never arguments or result. */
    private fun recordRead(name: String) {
        val at = System.currentTimeMillis()
        scope.launch {
            runCatching {
                prefsStore.update { it.copy(phoneToolReads = it.phoneToolReads + (name to at)) }
            }
        }
    }

    private companion object {
        const val HOME_SHOW = "home_show"
    }

    private inner class RecordingTool(private val inner: PhoneTool) : PhoneTool {
        override val name: String get() = inner.name
        override val title: String get() = inner.title
        override val description: String get() = inner.description
        override val inputSchema: JsonObject get() = inner.inputSchema
        override val needs: List<String> get() = inner.needs

        override suspend fun call(args: JsonObject): PhoneToolResult {
            recordRead(inner.name)
            return inner.call(args)
        }
    }
}
