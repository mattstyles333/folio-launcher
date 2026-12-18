package com.folio.launcher.home

/** One page the home pager can hold, keyed by the wire name the hub's config uses. */
enum class HomePage(val wire: String) {
    Notebook("notebook"),
    Home("home"),
    Sessions("sessions"),
    Day("day"),
    Gym("gym");

    companion object {
        fun fromWire(wire: String): HomePage? = entries.firstOrNull { it.wire == wire }
    }
}

/** The pages the pager holds, left to right, and where home sits in them. */
data class PageLayout(
    val pages: List<HomePage>,
    val homeIndex: Int,
) {
    fun indexOf(page: HomePage): Int = pages.indexOf(page)
}

/** Today's only single-page layout: home alone, no pager. */
val HomeOnlyLayout = PageLayout(pages = listOf(HomePage.Home), homeIndex = 0)

/**
 * Pure resolver from the configured page order to the pager's layout.
 *
 * Unknown or unavailable entries are dropped, each page appears once, home is always present
 * exactly once (even when the order names it more than once or not at all), and [firstRight],
 * when available, sits directly right of home.
 */
object PageOrder {
    /** The hub contract's default `pages.order`. */
    val DEFAULT_ORDER: List<String> = listOf("notebook", "home", "sessions", "day", "gym")

    fun resolve(
        order: List<String>,
        available: Set<HomePage>,
        firstRight: HomePage? = null,
    ): PageLayout {
        val kept = ArrayList<HomePage>(order.size + 1)
        for (wire in order) {
            val page = HomePage.fromWire(wire) ?: continue
            if (page !in available || page in kept) continue
            kept.add(page)
        }
        if (HomePage.Home !in kept) {
            // Home is never missing: put it where the default order has it, before the pages that
            // follow home there.
            val fallback = DEFAULT_ORDER.mapNotNull { HomePage.fromWire(it) }
            val afterHome = fallback.dropWhile { it != HomePage.Home }.drop(1).toSet()
            val at = kept.indexOfFirst { it in afterHome }.let { if (it < 0) kept.size else it }
            kept.add(at, HomePage.Home)
        }
        if (firstRight != null && firstRight != HomePage.Home && firstRight in available) {
            kept.remove(firstRight)
            kept.add(kept.indexOf(HomePage.Home) + 1, firstRight)
        }
        return PageLayout(pages = kept.toList(), homeIndex = kept.indexOf(HomePage.Home))
    }
}
