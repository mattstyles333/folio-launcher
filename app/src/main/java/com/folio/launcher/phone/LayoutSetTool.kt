package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import com.folio.launcher.data.AppIndex
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.SlotPref
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Changes Opagent's own layout: the dock's four pins and which apps are hidden from the app
 * sheet. Every argument is validated before anything changes; an invalid call changes nothing
 * and names each problem. Successful changes are logged for Settings to show and undo.
 */
internal class LayoutSetTool(
    private val app: Context,
    private val hands: () -> AgentHands? = { PhoneTools.hands },
) : PhoneTool {
    override val name: String = NAME
    override val title: String = "Layout: change"
    override val description: String =
        "Changes the owner's launcher. Use only when he asked for the change or it clearly helps him; every change is shown to him and can be undone. Sets the dock's four pins and hides or unhides apps in the app sheet in one validated call; nothing changes if any package is invalid."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("pins") {
                put("type", "array")
                put("description", "Exactly four installed, launchable package names for the dock, in order; no duplicates.")
                putJsonObject("items") { put("type", "string") }
            }
            putJsonObject("hide") {
                put("type", "array")
                put("description", "Installed package names to hide from the app sheet.")
                putJsonObject("items") { put("type", "string") }
            }
            putJsonObject("unhide") {
                put("type", "array")
                put("description", "Installed package names to show again in the app sheet.")
                putJsonObject("items") { put("type", "string") }
            }
        }
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val folio = app.applicationContext as? FolioApp
            ?: return PhoneToolResult(UNAVAILABLE, isError = true)
        return try {
            val problems = LinkedHashSet<String>()
            val known = setOf("pins", "hide", "unhide")
            for (key in args.keys) {
                if (key !in known) problems += "unknown argument: $key"
            }
            if (args.keys.none { it in known }) {
                return PhoneToolResult("Send at least one of pins, hide or unhide. Nothing was changed.", isError = true)
            }

            val prefs = folio.prefsStore.data.first()
            val apps = runCatching { folio.appRepository.apps.value }.getOrDefault(emptyList())
            val index = AppIndex(apps)

            val pins = if (args.containsKey("pins")) parsePackages("pins", args["pins"], problems) else null
            val hide = if (args.containsKey("hide")) parsePackages("hide", args["hide"], problems, exactFour = false) else null
            val unhide = if (args.containsKey("unhide")) parsePackages("unhide", args["unhide"], problems, exactFour = false) else null

            val pinList = pins ?: emptyList()
            val hideList = hide ?: emptyList()
            val unhideList = unhide ?: emptyList()
            for (pkg in pinList + hideList + unhideList) {
                if (index.find(pkg, null) == null) problems += "unknown package: $pkg"
            }
            for (pkg in hideList) {
                if (pkg in unhideList) problems += "$pkg is in both hide and unhide"
            }
            val finalHidden = (prefs.hiddenPackages.toSet() - unhideList.toSet()) + hideList.toSet()
            if (pins != null) {
                for (pkg in pinList) {
                    if (pkg in finalHidden) problems += "$pkg cannot be both pinned and hidden"
                }
            }
            if (problems.isNotEmpty()) {
                return PhoneToolResult(
                    "Nothing was changed: ${problems.joinToString("; ")}.",
                    isError = true,
                )
            }

            val setter = hands() ?: return PhoneToolResult(NOT_READY, isError = true)
            val store = runCatching { folio.agentChangesStore }.getOrNull()
                ?: return PhoneToolResult(UNAVAILABLE, isError = true)

            val oldSlots = Ranking.railSlots(prefs.slots)
            val oldHidden = prefs.hiddenPackages.distinct()
            val pinApps = pinList.mapNotNull { index.find(it, null) }
            val requestedPinSlots = if (pins != null) {
                pinApps.map { SlotPref(it.packageName, it.activityName, pinned = true) }
            } else {
                null
            }
            val pinsChanged = requestedPinSlots != null && requestedPinSlots != oldSlots
            val hideChanged = hideList.filter { pkg ->
                pkg !in oldHidden || oldSlots.any { it.packageName == pkg }
            }
            val unhideChanged = unhideList.filter { it in oldHidden }

            val finalSlots = run {
                var slots = requestedPinSlots?.takeIf { pinsChanged } ?: oldSlots
                if (hideList.isNotEmpty()) {
                    val hiddenNow = hideList.toSet()
                    slots = slots.map { slot -> if (slot.packageName in hiddenNow) SlotPref() else slot }
                }
                slots
            }
            val finalHiddenList = run {
                val afterUnhide = oldHidden.filterNot { it in unhideList.toSet() }
                (afterUnhide + hideList.filter { it !in afterUnhide }).distinct()
            }
            val changed = ArrayList<String>()
            if (pinsChanged) changed += "pins"
            for (pkg in hideChanged) changed += "hide:$pkg"
            for (pkg in unhideChanged) changed += "unhide:$pkg"

            if (changed.isNotEmpty()) {
                for (pkg in unhideChanged) {
                    index.find(pkg, null)?.let { setter.unhidePackage(it) }
                }
                if (pinsChanged) setter.setPins(pinApps)
                for (pkg in hideChanged) {
                    index.find(pkg, null)?.let { setter.hidePackage(it) }
                }

                val parts = ArrayList<String>()
                if (pinsChanged) {
                    val labels = pinApps.map { it.label }
                    parts += "dock: ${labels.joinToString(", ")}"
                }
                if (hideChanged.isNotEmpty()) {
                    val labels = hideChanged.map { pkg -> index.find(pkg, null)?.label ?: pkg }
                    parts += "hid ${labels.joinToString(", ")}"
                }
                if (unhideChanged.isNotEmpty()) {
                    val labels = unhideChanged.map { pkg -> index.find(pkg, null)?.label ?: pkg }
                    parts += "unhid ${labels.joinToString(", ")}"
                }
                store.append(
                    AgentChangeEntry(
                        id = UUID.randomUUID().toString(),
                        atMs = System.currentTimeMillis(),
                        tool = NAME,
                        line = parts.joinToString("; "),
                        previousSlots = oldSlots,
                        previousHidden = oldHidden,
                    ),
                )
            }

            val body = buildJsonObject {
                putJsonArray("pins") {
                    finalSlots.mapNotNull { it.packageName }.forEach { add(JsonPrimitive(it)) }
                }
                put("hidden_count", finalHiddenList.size)
                putJsonArray("changed") {
                    changed.forEach { add(JsonPrimitive(it)) }
                }
            }
            PhoneToolResult(body.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneToolResult(UNAVAILABLE, isError = true)
        }
    }

    private fun parsePackages(
        name: String,
        raw: Any?,
        problems: MutableSet<String>,
        exactFour: Boolean = true,
    ): List<String>? {
        val array = raw as? JsonArray
        if (array == null) {
            problems += "$name must be an array of package names"
            return null
        }
        if (exactFour && array.size != 4) {
            problems += "$name must have exactly four package names (got ${array.size})"
        }
        val items = ArrayList<String>()
        val seen = HashSet<String>()
        array.forEachIndexed { index, element ->
            val pkg = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (pkg == null) {
                problems += "$name[$index] is not a package name"
                return@forEachIndexed
            }
            items += pkg
            if (!seen.add(pkg)) problems += "duplicate in $name: $pkg"
        }
        return items
    }

    companion object {
        const val NAME = "layout_set"
        private const val UNAVAILABLE = "Opagent's layout can't be changed right now."
        private const val NOT_READY = "Opagent's layout isn't available right now."
    }
}
