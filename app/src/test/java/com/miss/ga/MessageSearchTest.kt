package com.miss.ga

import android.provider.Telephony
import com.miss.ga.data.model.ConversationThread
import com.miss.ga.data.model.SearchMessageResult
import com.miss.ga.data.repository.isSearchResultCapped
import com.miss.ga.ui.viewmodel.ChatViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSearchTest {

    @Test
    fun testSearchFilteringMatchesMultipleMessagesInThread() {
        val messages = listOf(
            SearchMessageResult(
                messageId = 1L,
                threadId = 100L,
                address = "+989121112233",
                contactName = "Reza",
                body = "سلام جلسه کاری امروز ساعت ۴ برگزار میشه",
                date = 1700000000000L,
                read = true,
                type = 1
            ),
            SearchMessageResult(
                messageId = 2L,
                threadId = 100L,
                address = "+989121112233",
                contactName = "Reza",
                body = "فایل گزارش جلسه رو هم برات فرستادم",
                date = 1700000010000L,
                read = true,
                type = 1
            ),
            SearchMessageResult(
                messageId = 3L,
                threadId = 200L,
                address = "+989129998877",
                contactName = "Sara",
                body = "تخفیف ویژه آخر هفته",
                date = 1700000020000L,
                read = true,
                type = 1
            )
        )

        val query = "جلسه"
        val filtered = messages.filter { it.body.contains(query, ignoreCase = true) }

        assertEquals(2, filtered.size)
        assertTrue(filtered.any { it.messageId == 1L })
        assertTrue(filtered.any { it.messageId == 2L })
    }

    @Test
    fun testChatNavTargetMessageIdParameter() {
        val navWithTarget = ChatNav(
            threadId = 100L,
            address = "+989121112233",
            contactName = "Reza",
            initialMessageId = 2L
        )

        assertEquals(100L, navWithTarget.threadId)
        assertEquals(2L, navWithTarget.initialMessageId)
        assertEquals("+989121112233", navWithTarget.address)
    }

    @Test
    fun testSearchSnippetHighlightMatching() {
        val body = "کد تایید ورود شما به سیستم: 849201"
        val query = "تایید"

        val lowerBody = body.lowercase()
        val lowerQuery = query.lowercase()

        val matchIndex = lowerBody.indexOf(lowerQuery)
        assertTrue(matchIndex >= 0)
        assertEquals("تایید", body.substring(matchIndex, matchIndex + query.length))
    }

    @Test
    fun testContactsOnlyFiltering() {
        val threads = listOf(
            ConversationThread(
                threadId = 1L,
                address = "+989121112233",
                contactName = "Reza",
                snippet = "سلام",
                date = 1700000000000L,
                messageCount = 5,
                unreadCount = 0
            ),
            ConversationThread(
                threadId = 2L,
                address = "10008899",
                contactName = null,
                snippet = "تخفیف ویژه",
                date = 1700000010000L,
                messageCount = 1,
                unreadCount = 0
            ),
            ConversationThread(
                threadId = 3L,
                address = "+989125556677",
                contactName = "Sara",
                snippet = "کجایی؟",
                date = 1700000020000L,
                messageCount = 2,
                unreadCount = 1
            )
        )

        val contactsOnly = threads.filter { it.isContact }
        assertEquals(2, contactsOnly.size)
        assertTrue(contactsOnly.all { !it.contactName.isNullOrBlank() })
    }

    @Test
    fun testChatNavInitialSearchQueryParameter() {
        val nav = ChatNav(
            threadId = 42L,
            address = "+989121112233",
            contactName = "Reza",
            initialMessageId = 99L,
            initialSearchQuery = "کد تایید"
        )
        assertEquals("کد تایید", nav.initialSearchQuery)
        assertEquals(99L, nav.initialMessageId)

        val defaultNav = ChatNav(threadId = 42L, address = "+989121112233")
        assertEquals(null, defaultNav.initialSearchQuery)
    }

    @Test
    fun testSearchMessageResultIsSentHelper() {
        val sent = SearchMessageResult(
            messageId = 10L,
            threadId = 1L,
            address = "+989121112233",
            contactName = "Reza",
            body = "Sent text",
            date = 1700000000000L,
            read = true,
            type = 2 // MESSAGE_TYPE_SENT
        )
        val inbox = sent.copy(messageId = 11L, type = 1)
        assertTrue(sent.isSent)
        assertTrue(!inbox.isSent)
    }

    @Test
    fun testSearchMessageResultIsUnreadExcludesOutgoingDraftAndSpam() {
        val base = SearchMessageResult(
            messageId = 1L,
            threadId = 1L,
            address = "+989121112233",
            contactName = "Reza",
            body = "Unread test",
            date = 1700000000000L,
            read = false,
            type = Telephony.Sms.MESSAGE_TYPE_INBOX,
            isSpam = false
        )

        assertTrue(base.isUnread)
        assertFalse(base.copy(read = true).isUnread)
        assertFalse(base.copy(isSpam = true).isUnread)
        assertFalse(base.copy(type = Telephony.Sms.MESSAGE_TYPE_SENT).isUnread)
        assertFalse(base.copy(type = Telephony.Sms.MESSAGE_TYPE_OUTBOX).isUnread)
        assertFalse(base.copy(type = Telephony.Sms.MESSAGE_TYPE_FAILED).isUnread)
        assertFalse(base.copy(type = Telephony.Sms.MESSAGE_TYPE_QUEUED).isUnread)
        assertFalse(base.copy(type = Telephony.Sms.MESSAGE_TYPE_DRAFT).isUnread)
    }

    @Test
    fun testIsSearchResultCappedRespectsScanLimitAndResultLimit() {
        assertFalse(isSearchResultCapped(resultCount = 100, limit = 100, hitScanLimit = false))
        assertTrue(isSearchResultCapped(resultCount = 101, limit = 100, hitScanLimit = false))
        assertTrue(isSearchResultCapped(resultCount = 42, limit = 100, hitScanLimit = true))
        assertTrue(isSearchResultCapped(resultCount = 0, limit = 100, hitScanLimit = true))
    }

    @Test
    fun testShouldYieldToMatchWindow() {
        assertTrue(
            ChatViewModel.shouldYieldToMatchWindow(
                forceLatest = false,
                isJumpToMatchActive = true,
                hasMoreNewer = false,
                hasMessages = false
            )
        )
        assertTrue(
            ChatViewModel.shouldYieldToMatchWindow(
                forceLatest = false,
                isJumpToMatchActive = false,
                hasMoreNewer = true,
                hasMessages = true
            )
        )
        assertFalse(
            ChatViewModel.shouldYieldToMatchWindow(
                forceLatest = false,
                isJumpToMatchActive = false,
                hasMoreNewer = true,
                hasMessages = false
            )
        )
        assertFalse(
            ChatViewModel.shouldYieldToMatchWindow(
                forceLatest = true,
                isJumpToMatchActive = true,
                hasMoreNewer = true,
                hasMessages = true
            )
        )
    }

    @Test
    fun testShouldKeepInitialLoading() {
        assertTrue(
            ChatViewModel.shouldKeepInitialLoading(
                forceLatest = false,
                initialMessageId = null,
                initialSearchPending = true,
                isJumpToMatchActive = false
            )
        )
        assertTrue(
            ChatViewModel.shouldKeepInitialLoading(
                forceLatest = false,
                initialMessageId = 10L,
                initialSearchPending = false,
                isJumpToMatchActive = true
            )
        )
        assertFalse(
            ChatViewModel.shouldKeepInitialLoading(
                forceLatest = false,
                initialMessageId = 10L,
                initialSearchPending = true,
                isJumpToMatchActive = false
            )
        )
        assertFalse(
            ChatViewModel.shouldKeepInitialLoading(
                forceLatest = true,
                initialMessageId = null,
                initialSearchPending = true,
                isJumpToMatchActive = true
            )
        )
    }

    @Test
    fun testResolveEffectiveHighlightIdClearsStaleHighlightDuringActiveSearch() {
        assertNull(
            ChatViewModel.resolveEffectiveHighlightId(
                isSearchActive = true,
                activeSearchMatchMessageId = null,
                highlightedMessageId = 99L
            )
        )
        assertEquals(
            42L,
            ChatViewModel.resolveEffectiveHighlightId(
                isSearchActive = true,
                activeSearchMatchMessageId = 42L,
                highlightedMessageId = 99L
            )
        )
        assertEquals(
            99L,
            ChatViewModel.resolveEffectiveHighlightId(
                isSearchActive = false,
                activeSearchMatchMessageId = 42L,
                highlightedMessageId = 99L
            )
        )
    }

    @Test
    fun testConversationThreadIsUnreadMatchesSpamIndicatorRule() {
        val base = ConversationThread(
            threadId = 1L,
            address = "+989121112233",
            contactName = "Reza",
            snippet = "Hello",
            date = 1700000000000L,
            messageCount = 1,
            unreadCount = 0,
            isUnreadSpam = false,
            isMarkedUnread = false
        )

        assertFalse(base.isUnread)
        assertTrue(base.copy(unreadCount = 2).isUnread)
        assertTrue(base.copy(isMarkedUnread = true).isUnread)
        assertFalse(base.copy(unreadCount = 2, isUnreadSpam = true).isUnread)
        assertFalse(base.copy(isMarkedUnread = true, isUnreadSpam = true).isUnread)
        assertFalse(base.copy(unreadCount = 1, isMarkedUnread = true, isUnreadSpam = true).isUnread)
    }

    @Test
    fun testShouldCancelExistingMessagesLoadProtectsJumpToLatest() {
        assertFalse(
            ChatViewModel.shouldCancelExistingMessagesLoad(
                forceLatest = false,
                isJumpingToLatest = true,
                isExistingActive = true
            )
        )
        assertTrue(
            ChatViewModel.shouldCancelExistingMessagesLoad(
                forceLatest = true,
                isJumpingToLatest = true,
                isExistingActive = true
            )
        )
        assertTrue(
            ChatViewModel.shouldCancelExistingMessagesLoad(
                forceLatest = false,
                isJumpingToLatest = true,
                isExistingActive = false
            )
        )
        assertTrue(
            ChatViewModel.shouldCancelExistingMessagesLoad(
                forceLatest = false,
                isJumpingToLatest = false,
                isExistingActive = true
            )
        )
    }

    @Test
    fun testShouldClearInitialLoadingRequiresCommittedPageOrMessages() {
        assertFalse(
            ChatViewModel.shouldClearInitialLoading(
                isLoading = true,
                hasMessages = false,
                hasCommittedInitialLoad = false,
                isJumpToMatchActive = false
            )
        )
        assertTrue(
            ChatViewModel.shouldClearInitialLoading(
                isLoading = true,
                hasMessages = true,
                hasCommittedInitialLoad = false,
                isJumpToMatchActive = false
            )
        )
        assertTrue(
            ChatViewModel.shouldClearInitialLoading(
                isLoading = true,
                hasMessages = false,
                hasCommittedInitialLoad = true,
                isJumpToMatchActive = false
            )
        )
        assertFalse(
            ChatViewModel.shouldClearInitialLoading(
                isLoading = true,
                hasMessages = true,
                hasCommittedInitialLoad = true,
                isJumpToMatchActive = true
            )
        )
        assertFalse(
            ChatViewModel.shouldClearInitialLoading(
                isLoading = false,
                hasMessages = true,
                hasCommittedInitialLoad = true,
                isJumpToMatchActive = false
            )
        )
    }
}
