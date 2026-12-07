package top.niunaijun.blackboxa.view.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePageIdentityTest {
    @Test
    fun pageIdsUseCanonicalIdsAndAppendExactlyOneCreateSlot() {
        assertEquals(
            listOf(0, 5, 20, ProfilePageIdentity.CREATE_PROFILE_PAGE_ID),
            ProfilePageIdentity.buildPageIds(listOf(20, 5, 0, 5, -1))
        )
    }

    @Test
    fun pagerPositionIsNeverTreatedAsUserId() {
        val ids = ProfilePageIdentity.buildPageIds(listOf(0, 5, 20))
        assertEquals(2, ProfilePageIdentity.positionForUserId(ids, 20))
        assertEquals(1, ProfilePageIdentity.positionForUserId(ids, 5))
        assertEquals(-1, ProfilePageIdentity.positionForUserId(ids, 2))
    }

    @Test
    fun createPageHasDedicatedNonPersistableIdentity() {
        val placeholder = ProfilePageIdentity.CREATE_PROFILE_PAGE_ID
        assertTrue(ProfilePageIdentity.isCreateProfilePage(placeholder))
        assertFalse(ProfilePageIdentity.isRealUserId(placeholder))
        assertTrue(ProfilePageIdentity.isRealUserId(0))
    }

    @Test
    fun stableIdsAreBasedOnUserIdsNotPagerPositions() {
        assertEquals(5L, ProfilePageIdentity.stableItemId(5))
        assertEquals(
            Long.MIN_VALUE,
            ProfilePageIdentity.stableItemId(ProfilePageIdentity.CREATE_PROFILE_PAGE_ID)
        )
    }
}
