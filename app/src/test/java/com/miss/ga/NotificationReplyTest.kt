package com.miss.ga

import android.content.Intent
import com.miss.ga.engine.NotificationHelper
import com.miss.ga.receiver.NotificationActionReceiver
import com.miss.ga.receiver.NotificationActions
import com.miss.ga.receiver.SmsSendTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationReplyTest {

    @Test
    fun extractReplyTextPrefersReplyKeyAndTrimsWhitespace() {
        val result = NotificationActionReceiver.extractReplyTextFromEntries(
            entries = mapOf(
                NotificationActions.KEY_REPLY_TEXT to "  On my way!  ",
                Intent.EXTRA_TEXT to "fallback"
            )
        )
        assertEquals("On my way!", result)
    }

    @Test
    fun extractReplyTextFallsBackWhenReplyKeyMissingOrBlank() {
        val fromExtraText = NotificationActionReceiver.extractReplyTextFromEntries(
            entries = mapOf(
                NotificationActions.KEY_REPLY_TEXT to "   ",
                Intent.EXTRA_TEXT to "  See you soon  "
            )
        )
        assertEquals("See you soon", fromExtraText)

        val fromOtherBundleKey = NotificationActionReceiver.extractReplyTextFromEntries(
            entries = mapOf("custom_remote_input_key" to "Got it")
        )
        assertEquals("Got it", fromOtherBundleKey)

        val fromDirectFallback = NotificationActionReceiver.extractReplyTextFromEntries(
            entries = emptyMap(),
            fallbackText = " Direct extra reply "
        )
        assertEquals("Direct extra reply", fromDirectFallback)
    }

    @Test
    fun extractReplyTextReturnsNullForEmptyOrWhitespaceOnlyInput() {
        assertNull(NotificationActionReceiver.extractReplyTextFromEntries(emptyMap(), null))
        assertNull(NotificationActionReceiver.extractReplyTextFromEntries(emptyMap(), "   \n\t  "))
        assertNull(
            NotificationActionReceiver.extractReplyTextFromEntries(
                entries = mapOf(NotificationActions.KEY_REPLY_TEXT to "   "),
                fallbackText = ""
            )
        )
    }

    @Test
    fun actionUriIsDistinctAcrossThreadsAndActions() {
        val replyThread1 = NotificationHelper.actionUriString(NotificationActions.ACTION_REPLY, 1L)
        val replyThread2 = NotificationHelper.actionUriString(NotificationActions.ACTION_REPLY, 2L)
        val markReadThread1 = NotificationHelper.actionUriString(NotificationActions.ACTION_MARK_READ, 1L)
        val deleteThread1 = NotificationHelper.actionUriString(NotificationActions.ACTION_DELETE, 1L)
        val copyOtpThread1 = NotificationHelper.actionUriString(NotificationActions.ACTION_COPY_OTP, 1L)

        val allUris = setOf(replyThread1, replyThread2, markReadThread1, deleteThread1, copyOtpThread1)
        assertEquals(5, allUris.size)
    }

    @Test
    fun notificationIdAvoidsGroupSummaryCollision() {
        val collidingThreadId = NotificationHelper.GROUP_SUMMARY_NOTIFICATION_ID.toLong()
        val resolvedId = NotificationHelper.notificationIdFor(collidingThreadId)
        assertNotEquals(NotificationHelper.GROUP_SUMMARY_NOTIFICATION_ID, resolvedId)

        assertEquals(101, NotificationHelper.notificationIdFor(101L))
        assertEquals(0, NotificationHelper.notificationIdFor(0L))
    }

    @Test
    fun groupSummaryIsOmittedForZeroOrOneNotification() {
        assertNull(NotificationHelper.computeGroupSummary(emptyList()))

        val single = listOf(
            NotificationHelper.GroupSummaryItem(
                notificationId = 1,
                title = "Alice",
                text = "Hello",
                timestamp = 1000L
            )
        )
        assertNull(NotificationHelper.computeGroupSummary(single))
    }

    @Test
    fun groupSummaryBuildsOrderedLinesAndUpdatesWhenChildCancelled() {
        val items = listOf(
            NotificationHelper.GroupSummaryItem(1, "Alice", "First", 1000L),
            NotificationHelper.GroupSummaryItem(2, "Bob", "Second", 3000L),
            NotificationHelper.GroupSummaryItem(3, "Charlie", "Third", 2000L)
        )
        val summary = NotificationHelper.computeGroupSummary(items)
        assertNotNull(summary)
        assertEquals(3, summary!!.count)
        assertEquals(
            listOf("Bob: Second", "Charlie: Third", "Alice: First"),
            summary.lines
        )

        // Simulate replying to Bob (id=2) and cancelling Bob's notification -> 2 remain
        val afterReply = items.filterNot { it.notificationId == 2 }
        val updatedSummary = NotificationHelper.computeGroupSummary(afterReply)
        assertNotNull(updatedSummary)
        assertEquals(2, updatedSummary!!.count)
        assertEquals(listOf("Charlie: Third", "Alice: First"), updatedSummary.lines)

        // Simulate replying to Charlie (id=3) -> only 1 remains, summary should cancel
        val afterSecondReply = afterReply.filterNot { it.notificationId == 3 }
        assertNull(NotificationHelper.computeGroupSummary(afterSecondReply))
    }

    @Test
    fun groupSummaryCapsVisibleLinesAtFiveAndHandlesBlankTitleOrText() {
        val items = (1..7).map { idx ->
            NotificationHelper.GroupSummaryItem(
                notificationId = idx,
                title = if (idx == 7) "" else "Sender $idx",
                text = if (idx == 6) "" else "Msg $idx",
                timestamp = idx * 1000L
            )
        }
        val summary = NotificationHelper.computeGroupSummary(items)!!
        assertEquals(7, summary.count)
        assertEquals(5, summary.lines.size)
        assertEquals("Msg 7", summary.lines[0])
        assertEquals("Sender 6", summary.lines[1])
        assertTrue(summary.lines[2] == "Sender 5: Msg 5")
    }

    @Test
    fun smsSendTrackerSafelyIgnoresNegativeFireAndForgetToken() {
        SmsSendTracker.onPartResult(-1L, 1, true)
        SmsSendTracker.onPartResult(-1L, 2, false)
        SmsSendTracker.cancel(-1L)
    }

    @Test
    fun actionUriDisambiguatesUnresolvedThreadBySender() {
        val unresolvedA = NotificationHelper.actionUriString(NotificationActions.ACTION_REPLY, 0L, "+15550001")
        val unresolvedB = NotificationHelper.actionUriString(NotificationActions.ACTION_REPLY, 0L, "+15550002")
        assertNotEquals(unresolvedA, unresolvedB)

        val resolved = NotificationHelper.actionUriString(NotificationActions.ACTION_REPLY, 42L, "+15550001")
        val resolvedNoSender = NotificationHelper.actionUriString(NotificationActions.ACTION_REPLY, 42L)
        assertEquals(resolvedNoSender, resolved)
    }

    @Test
    fun groupSummaryTracksAlertVsSilentChannelRequirement() {
        val silentOnly = listOf(
            NotificationHelper.GroupSummaryItem(1, "Alice", "Muted 1", 1000L, isAlert = false),
            NotificationHelper.GroupSummaryItem(2, "Bob", "Muted 2", 2000L, isAlert = false)
        )
        val silentSummary = NotificationHelper.computeGroupSummary(silentOnly)!!
        assertFalse(silentSummary.hasAlertChild)

        val mixed = listOf(
            NotificationHelper.GroupSummaryItem(1, "Alice", "Muted 1", 1000L, isAlert = false),
            NotificationHelper.GroupSummaryItem(2, "Bob", "Normal 2", 2000L, isAlert = true)
        )
        val mixedSummary = NotificationHelper.computeGroupSummary(mixed)!!
        assertTrue(mixedSummary.hasAlertChild)
    }

    @Test
    fun mergeGroupSummaryItemsHandlesBackToBackPostsAndSwipeDismissal() {
        val tracked = linkedMapOf<Int, NotificationHelper.TrackedSummaryItem>()

        val item1 = NotificationHelper.GroupSummaryItem(1, "Alice", "Msg 1", 1000L, isAlert = true)
        val afterFirst = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = emptyList(),
            postedItem = item1,
            nowMillis = 10_000L
        )
        assertEquals(1, afterFirst.size)

        // Second notification arrives 5ms later before activeNotifications reflects item1
        val item2 = NotificationHelper.GroupSummaryItem(2, "Bob", "Msg 2", 1005L, isAlert = true)
        val afterSecond = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = emptyList(),
            postedItem = item2,
            nowMillis = 10_005L
        )
        assertEquals(2, afterSecond.size)
        assertNotNull(NotificationHelper.computeGroupSummary(afterSecond))

        // System now reports both; then user swipes away item1 -> item1 removed once unseen after being seen
        val seenBoth = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = listOf(item1, item2),
            nowMillis = 10_100L
        )
        assertEquals(2, seenBoth.size)

        val afterUserSwipedItem1 = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = listOf(item2),
            nowMillis = 10_200L
        )
        assertEquals(listOf(item2), afterUserSwipedItem1)

        // App explicitly cancels item2
        val afterCancelItem2 = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = listOf(item2),
            excludedNotificationId = 2,
            nowMillis = 10_300L
        )
        assertTrue(afterCancelItem2.isEmpty())
    }

    @Test
    fun mergeGroupSummaryItemsHandlesNullSystemActiveListAndGraceExpiration() {
        val tracked = linkedMapOf<Int, NotificationHelper.TrackedSummaryItem>()
        val item1 = NotificationHelper.GroupSummaryItem(1, "Alice", "Msg 1", 1000L, isAlert = true)
        val item2 = NotificationHelper.GroupSummaryItem(2, "Bob", "Msg 2", 2000L, isAlert = true)

        // When systemActiveItems is null, tracked items are preserved and excluded item is removed
        NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = null,
            postedItem = item1,
            nowMillis = 1_000L
        )
        val withTwo = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = null,
            postedItem = item2,
            nowMillis = 1_100L
        )
        assertEquals(2, withTwo.size)

        val afterExclude = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = null,
            excludedNotificationId = 1,
            nowMillis = 1_200L
        )
        assertEquals(listOf(item2), afterExclude)

        // Item2 was never seen in systemActiveItems; once grace period expires it is pruned
        val afterGraceExpired = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = emptyList(),
            nowMillis = 1_100L + NotificationHelper.PENDING_SYNC_GRACE_MS
        )
        assertTrue(afterGraceExpired.isEmpty())
    }

    @Test
    fun mergeGroupSummaryItemsUpdatesSeenItemInPlaceAndPreservesPostedAt() {
        val tracked = linkedMapOf<Int, NotificationHelper.TrackedSummaryItem>()
        val initial = NotificationHelper.GroupSummaryItem(10, "Alice", "First", 1_000L, isAlert = true)

        NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = emptyList(),
            postedItem = initial,
            nowMillis = 5_000L
        )

        val systemUpdated = NotificationHelper.GroupSummaryItem(10, "Alice", "Updated", 2_000L, isAlert = false)
        val merged = NotificationHelper.mergeGroupSummaryItems(
            trackedItems = tracked,
            systemActiveItems = listOf(systemUpdated),
            nowMillis = 5_500L
        )

        assertEquals(listOf(systemUpdated), merged)
        val trackedEntry = tracked[10]!!
        assertTrue(trackedEntry.seenInSystem)
        assertEquals(5_000L, trackedEntry.postedAtMillis)
    }
}
