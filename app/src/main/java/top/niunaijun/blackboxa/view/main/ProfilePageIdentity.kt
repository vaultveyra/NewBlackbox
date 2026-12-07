package top.niunaijun.blackboxa.view.main

/**
 * Separates pager positions from durable virtual-user IDs.
 * The add-profile page is a UI-only sentinel and must never reach Engine APIs.
 */
object ProfilePageIdentity {
    const val CREATE_PROFILE_PAGE_ID: Int = -2
    private const val CREATE_PROFILE_STABLE_ID: Long = Long.MIN_VALUE

    fun buildPageIds(activeUserIds: Collection<Int>): List<Int> {
        val pages = activeUserIds
            .filter { it >= 0 }
            .distinct()
            .sorted()
            .toMutableList()
        pages.add(CREATE_PROFILE_PAGE_ID)
        return pages
    }

    fun isRealUserId(userId: Int): Boolean = userId >= 0

    fun isCreateProfilePage(userId: Int): Boolean =
        userId == CREATE_PROFILE_PAGE_ID

    fun positionForUserId(pageUserIds: List<Int>, userId: Int): Int =
        pageUserIds.indexOf(userId)

    fun stableItemId(userId: Int): Long {
        return if (isCreateProfilePage(userId)) {
            CREATE_PROFILE_STABLE_ID
        } else {
            require(userId >= 0) { "Invalid pager identity: $userId" }
            userId.toLong()
        }
    }
}
