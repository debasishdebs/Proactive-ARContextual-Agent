package com.rokid.context.phone.ui.banner

/** Page-keeping rule for the Home banner pager (ruling 2026-11-13); pure so it is unit-tested without Compose. */
object BannerPaging {
    /**
     * The page to show after the banner list became [kinds] (severity order): the page of [anchorKind] (the banner the user was on)
     * if it still exists, so a banner appearing above it never moves the user; otherwise [anchorPage] clamped to the new list.
     * Always a valid index (0 for an empty list).
     */
    fun pageAfterChange(anchorKind: BannerKind?, anchorPage: Int, kinds: List<BannerKind>, previousKinds: List<BannerKind> = emptyList()): Int {
        if (kinds.isEmpty()) return 0
        // The one exception to "a banner appearing above never moves the user" (owner, 9 Dec): the cloud-model warning must not appear off-screen. It moves the pager ONCE, when it newly becomes the top banner.
        if (cloudTookOver(previousKinds, kinds)) return 0
        val same = if (anchorKind == null) -1 else kinds.indexOf(anchorKind)
        return if (same >= 0) same else anchorPage.coerceIn(0, kinds.lastIndex)
    }

    /** The cloud-model warning is the top banner now and was not before (it appeared, or the banner above it cleared). */
    fun cloudTookOver(previousKinds: List<BannerKind>, kinds: List<BannerKind>): Boolean =
        kinds.firstOrNull() == BannerKind.CLOUD_MODEL && previousKinds.firstOrNull() != BannerKind.CLOUD_MODEL

    /** "Banner 2 of 3": the pager's spoken position; only meaningful with two or more banners. */
    fun announce(page: Int, count: Int): String = "Banner ${page + 1} of $count"
}
