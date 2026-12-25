package com.miss.ga.ui.viewmodel

import android.app.Application
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import android.telephony.SubscriptionManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.miss.ga.data.db.MisgaDatabaseHelper
import com.miss.ga.data.model.FilterAction
import com.miss.ga.data.model.FilterRule
import com.miss.ga.data.model.PreferredSimMode
import com.miss.ga.data.model.RuleCategory
import com.miss.ga.data.model.RuleListType
import com.miss.ga.data.model.SenderPreference
import com.miss.ga.data.model.SenderTab
import com.miss.ga.data.model.SimInfo
import com.miss.ga.data.model.SmsMessage
import com.miss.ga.data.model.ScheduledMessage
import com.miss.ga.data.model.ThreadSearchMatch
import com.miss.ga.engine.NotificationHelper
import com.miss.ga.engine.ScheduledSmsManager
import com.miss.ga.data.repository.SendSmsResult
import com.miss.ga.data.repository.SmsRepository
import com.miss.ga.data.util.AppPreferences
import com.miss.ga.data.util.UserPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class PendingDispatch(
    val id: Long = System.currentTimeMillis(),
    val text: String,
    val subId: Int?,
    val totalSeconds: Int,
    val remainingSeconds: Int
)

data class ChatUiState(
    val isLoading: Boolean = true,
    val threadId: Long = 0,
    val address: String = "",
    val contactName: String? = null,
    val photoUri: String? = null,
    val contactLookupUri: String? = null,
    val messages: List<SmsMessage> = emptyList(),
    val senderPreference: SenderPreference? = null,
    val senderRules: List<FilterRule> = emptyList(),
    val isSending: Boolean = false,
    val error: String? = null,
    val hasMoreOlder: Boolean = true,
    val isLoadingOlder: Boolean = false,
    val hasMoreNewer: Boolean = false,
    val isLoadingMatchWindow: Boolean = false,
    val isSearchActive: Boolean = false,
    val searchQuery: String = "",
    val isSearchingInThread: Boolean = false,
    val searchMatches: List<ThreadSearchMatch> = emptyList(),
    val activeSearchMatchIndex: Int = -1,
    val isSearchCapped: Boolean = false,
    val pendingScrollToMessageId: Long? = null,
    val availableTabs: List<SenderTab> = emptyList(),
    val senderTabIds: Set<Long> = emptySet(),
    val availableSims: List<SimInfo> = emptyList(),
    val selectedSim: SimInfo? = null,
    val showShamsiDate: Boolean = false,
    val enableDateTapShamsiToggle: Boolean = true,
    val scheduledMessages: List<ScheduledMessage> = emptyList(),
    val pendingDispatch: PendingDispatch? = null,
    val undoSendEnabled: Boolean = false,
    val undoSendDelaySeconds: Int = 4
)

class ChatViewModel(
    application: Application,
    private val initialThreadId: Long,
    private val initialAddress: String,
    private val initialContactName: String?,
    private val initialMessageId: Long? = null,
    private val initialSubId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID,
    private val initialSearchQuery: String? = null,
    private val userPreferences: UserPreferences = AppPreferences(application)
) : AndroidViewModel(application) {

    private val repository = SmsRepository(application)
    private val dbHelper = MisgaDatabaseHelper.getInstance(application)
    private var userSelectedSubId: Int? = null
    val selectedMessageIds = mutableStateSetOf<Long>()
    var isSelectionMode by mutableStateOf(false)
    private set
    var isDeletingSelection by mutableStateOf(false)
    private set
    private var messagesJob: Job? = null
    private var olderJob: Job? = null
    private var inThreadSearchJob: Job? = null
    private var jumpToMatchJob: Job? = null
    private var observerDebounceJob: Job? = null
    private var smsContentObserver: ContentObserver? = null
    private var dispatchJob: Job? = null
    private var pendingOnComplete: ((SendSmsResult) -> Unit)? = null
    private var draftJob: Job? = null
    private val draftMutex = Mutex()
    private var persistedDraft: String? = null
    @Volatile
    private var unsavedDraft: String? = null
    @Volatile
    private var isScreenResumed = false
    @Volatile
    private var initialSearchPending: Boolean = !initialSearchQuery.isNullOrBlank() && initialMessageId == null
    @Volatile
    private var hasCommittedInitialLoad: Boolean = false
    @Volatile
    private var isJumpingToLatest: Boolean = false

    private val _uiState = MutableStateFlow(
        ChatUiState(
            threadId = initialThreadId,
            address = initialAddress,
            contactName = initialContactName,
            showShamsiDate = userPreferences.showShamsiDate,
            enableDateTapShamsiToggle = userPreferences.enableDateTapShamsiToggle,
            undoSendEnabled = userPreferences.undoSendEnabled,
            undoSendDelaySeconds = userPreferences.undoSendDelaySeconds,
            isSearchActive = !initialSearchQuery.isNullOrBlank(),
            searchQuery = initialSearchQuery.orEmpty()
        )
    )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    init {
        registerSmsContentObserver()
        loadContactDetails()
        loadMessages()
        loadSenderSettings()
        loadTabs()
        if (!initialSearchQuery.isNullOrBlank()) {
            triggerInThreadSearch(
                query = initialSearchQuery.trim(),
                debounceMs = 0L,
                preferredMessageId = initialMessageId,
                autoScroll = initialMessageId == null
            )
        }
        viewModelScope.launch {
            dbHelper.rulesChanged.drop(1).collect {
                loadSenderSettings()
                loadMessages()
            }
        }
        viewModelScope.launch {
            dbHelper.prefsChanged.drop(1).collect {
                loadSenderSettings()
                loadMessages()
            }
        }
        viewModelScope.launch {
            dbHelper.spamMetaChanged.drop(1).collect {
                loadMessages()
            }
        }
        viewModelScope.launch {
            dbHelper.tabsChanged.collect {
                loadTabs()
            }
        }
        loadScheduledMessages()
        viewModelScope.launch {
            dbHelper.scheduledMessagesChanged.collect {
                loadScheduledMessages()
            }
        }
        viewModelScope.launch {
            repository.simRepository.observeActiveSims().collect { sims ->
                updateResolvedSim(sims = sims)
            }
        }
    }

    fun loadMessages(markAsRead: Boolean = isScreenResumed, forceLatest: Boolean = false) {
        if (!shouldCancelExistingMessagesLoad(
                forceLatest = forceLatest,
                isJumpingToLatest = isJumpingToLatest,
                isExistingActive = messagesJob?.isActive == true
            )
        ) {
            return
        }
        messagesJob?.cancel()
        if (forceLatest) {
            jumpToMatchJob?.cancel()
            jumpToMatchJob = null
            olderJob?.cancel()
            olderJob = null
            initialSearchPending = false
            isJumpingToLatest = true
        }
        lateinit var launchedJob: Job
        launchedJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var currentThreadId = _uiState.value.threadId
            if (currentThreadId <= 0L && initialAddress.isNotBlank()) {
                val resolvedId = repository.getOrCreateThreadId(initialAddress)
                if (resolvedId > 0L) {
                    currentThreadId = resolvedId
                    _uiState.value = _uiState.value.copy(threadId = resolvedId)
                }
            }
            if (markAsRead && currentThreadId > 0L) {
                repository.markThreadRead(currentThreadId, initialAddress)
            }
            // Don't overwrite a detached history window or active match jump while viewing an old search match
            val preFetchState = _uiState.value
            if (shouldYieldToMatchWindow(
                    forceLatest = forceLatest,
                    isJumpToMatchActive = jumpToMatchJob?.isActive == true,
                    hasMoreNewer = preFetchState.hasMoreNewer,
                    hasMessages = preFetchState.messages.isNotEmpty()
                )
            ) {
                return@launch
            }
            val wasDetachedWindow = preFetchState.hasMoreNewer && preFetchState.messages.isNotEmpty()
            val hadMessages = !forceLatest && preFetchState.messages.isNotEmpty() && !preFetchState.isLoading
            if (!hadMessages) {
                olderJob?.cancel()
                olderJob = null
                if (forceLatest && wasDetachedWindow) {
                    _uiState.value = _uiState.value.copy(
                        isLoadingMatchWindow = true,
                        isLoadingOlder = false
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        isLoading = true,
                        isLoadingOlder = false
                    )
                }
            }
            try {
                val page = repository.getMessagesForThread(
                    threadId = currentThreadId,
                    address = initialAddress,
                    beforeDate = null,
                    limit = MESSAGE_PAGE_SIZE
                )
                // Re-check after suspension in case an in-thread search jump loaded or started loading a window
                val postFetchState = _uiState.value
                if (shouldYieldToMatchWindow(
                        forceLatest = forceLatest,
                        isJumpToMatchActive = jumpToMatchJob?.isActive == true,
                        hasMoreNewer = postFetchState.hasMoreNewer,
                        hasMessages = postFetchState.messages.isNotEmpty()
                    )
                ) {
                    if (!hadMessages && postFetchState.isLoading && jumpToMatchJob?.isActive != true) {
                        _uiState.value = postFetchState.copy(isLoading = false)
                        updateResolvedSim(messages = _uiState.value.messages)
                    }
                    return@launch
                }
                if (!hadMessages) {
                    // Also avoid overwriting a contiguous match window populated while suspended
                    val currentBeforeCommit = _uiState.value
                    if (!forceLatest && currentBeforeCommit.messages.isNotEmpty()) {
                        val keepLoading = shouldKeepInitialLoading(
                            forceLatest = forceLatest,
                            initialMessageId = initialMessageId,
                            initialSearchPending = initialSearchPending,
                            isJumpToMatchActive = jumpToMatchJob?.isActive == true
                        )
                        if (!keepLoading && currentBeforeCommit.isLoading) {
                            _uiState.value = currentBeforeCommit.copy(isLoading = false)
                            updateResolvedSim(messages = _uiState.value.messages)
                        }
                        return@launch
                    }

                    if (initialMessageId != null && !forceLatest && page.none { it.id == initialMessageId }) {
                        val window = repository.getMessagesForThreadAround(
                            threadId = currentThreadId,
                            address = initialAddress,
                            targetMessageId = initialMessageId,
                            targetDate = null,
                            existingOldestDate = page.firstOrNull()?.date,
                            maxContiguousNewer = MAX_CONTIGUOUS_JUMP_GAP,
                            contextCount = TARGET_CONTEXT_COUNT
                        )
                        val afterWindowState = _uiState.value
                        if (shouldYieldToMatchWindow(
                                forceLatest = forceLatest,
                                isJumpToMatchActive = jumpToMatchJob?.isActive == true,
                                hasMoreNewer = afterWindowState.hasMoreNewer,
                                hasMessages = afterWindowState.messages.isNotEmpty()
                            )
                        ) {
                            if (afterWindowState.isLoading && jumpToMatchJob?.isActive != true) {
                                _uiState.value = afterWindowState.copy(isLoading = false)
                                updateResolvedSim(messages = _uiState.value.messages)
                            }
                            return@launch
                        }
                        if (afterWindowState.messages.isNotEmpty()) {
                            if (afterWindowState.isLoading && jumpToMatchJob?.isActive != true) {
                                _uiState.value = afterWindowState.copy(isLoading = false)
                                updateResolvedSim(messages = _uiState.value.messages)
                            }
                            return@launch
                        }
                        if (window.messages.isNotEmpty()) {
                            hasCommittedInitialLoad = true
                            if (window.isContinuousWithLatest && page.isNotEmpty()) {
                                val byId = LinkedHashMap<Long, SmsMessage>(window.messages.size + page.size)
                                for (msg in window.messages) byId[msg.id] = msg
                                for (msg in page) byId.putIfAbsent(msg.id, msg)
                                val merged = byId.values.sortedWith(compareBy<SmsMessage> { it.date }.thenBy { it.id })
                                _uiState.value = afterWindowState.copy(
                                    isLoading = false,
                                    isLoadingOlder = false,
                                    isLoadingMatchWindow = false,
                                    messages = merged,
                                    hasMoreOlder = window.hasMoreOlder,
                                    hasMoreNewer = false,
                                    pendingScrollToMessageId = initialMessageId,
                                    error = null
                                )
                            } else {
                                _uiState.value = afterWindowState.copy(
                                    isLoading = false,
                                    isLoadingOlder = false,
                                    isLoadingMatchWindow = false,
                                    messages = window.messages,
                                    hasMoreOlder = window.hasMoreOlder,
                                    hasMoreNewer = window.hasMoreNewer,
                                    pendingScrollToMessageId = initialMessageId,
                                    error = null
                                )
                            }
                            updateResolvedSim(messages = _uiState.value.messages)
                            return@launch
                        }
                    }

                    val current = _uiState.value
                    val keepInitialLoading = shouldKeepInitialLoading(
                        forceLatest = forceLatest,
                        initialMessageId = initialMessageId,
                        initialSearchPending = initialSearchPending,
                        isJumpToMatchActive = jumpToMatchJob?.isActive == true
                    )
                    val pendingId = when {
                        forceLatest && wasDetachedWindow -> page.lastOrNull()?.id
                        !forceLatest && initialMessageId != null && page.any { it.id == initialMessageId } -> initialMessageId
                        else -> current.pendingScrollToMessageId
                    }
                    hasCommittedInitialLoad = true
                    _uiState.value = current.copy(
                        isLoading = keepInitialLoading,
                        isLoadingOlder = false,
                        messages = page,
                        hasMoreOlder = page.size == MESSAGE_PAGE_SIZE,
                        hasMoreNewer = false,
                        isLoadingMatchWindow = if (jumpToMatchJob?.isActive == true) current.isLoadingMatchWindow else false,
                        pendingScrollToMessageId = pendingId,
                        error = null
                    )
                    if (!keepInitialLoading) {
                        updateResolvedSim(messages = _uiState.value.messages)
                    }
                } else {
                    val current = _uiState.value
                    val merged = mergeLatestPage(current.messages, page)
                    hasCommittedInitialLoad = true
                    _uiState.value = current.copy(
                        isLoading = false,
                        messages = merged,
                        hasMoreNewer = false,
                        error = null
                    )
                    updateResolvedSim(messages = merged)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val current = _uiState.value
                val keepMatchWindowLoading = jumpToMatchJob?.isActive == true
                _uiState.value = current.copy(
                    isLoading = if (keepMatchWindowLoading) current.isLoading else false,
                    isLoadingMatchWindow = if (keepMatchWindowLoading) current.isLoadingMatchWindow else false,
                    error = e.message ?: "Failed to load chat messages"
                )
            } finally {
                if (messagesJob === launchedJob) {
                    isJumpingToLatest = false
                    val current = _uiState.value
                    if (current.isLoadingMatchWindow && jumpToMatchJob?.isActive != true) {
                        _uiState.value = current.copy(isLoadingMatchWindow = false)
                    }
                }
            }
        }
        messagesJob = launchedJob
        launchedJob.start()
    }

    fun loadOlderMessages() {
        val state = _uiState.value
        if (!state.hasMoreOlder || state.isLoadingOlder || state.isLoading || state.isLoadingMatchWindow) return
        if (olderJob?.isActive == true || jumpToMatchJob?.isActive == true) return
        val startFirstId = state.messages.firstOrNull()?.id
        lateinit var launchedJob: Job
        launchedJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            _uiState.value = _uiState.value.copy(isLoadingOlder = true)
            try {
                val beforeDate = _uiState.value.messages.firstOrNull()?.date
                if (beforeDate == null) {
                    _uiState.value = _uiState.value.copy(
                        isLoadingOlder = false,
                        hasMoreOlder = false
                    )
                    return@launch
                }
                val currentThreadId = _uiState.value.threadId.takeIf { it > 0L } ?: initialThreadId
                val page = repository.getMessagesForThread(
                    threadId = currentThreadId,
                    address = initialAddress,
                    beforeDate = beforeDate,
                    limit = MESSAGE_PAGE_SIZE
                )
                val current = _uiState.value.messages
                if (current.isEmpty() || current.firstOrNull()?.id != startFirstId) {
                    return@launch
                }
                val existingIds = current.mapTo(HashSet()) { it.id }
                val older = page.filter { it.id !in existingIds }
                _uiState.value = _uiState.value.copy(
                    isLoadingOlder = false,
                    messages = older + current,
                    hasMoreOlder = page.size == MESSAGE_PAGE_SIZE && older.isNotEmpty()
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Handled in finally
            } finally {
                if (olderJob === launchedJob) {
                    _uiState.value = _uiState.value.copy(isLoadingOlder = false)
                }
            }
        }
        olderJob = launchedJob
        launchedJob.start()
    }

    private suspend fun loadUntilMessageVisible(
        messageId: Long,
        targetDate: Long? = null
    ) {
        val state = _uiState.value
        if (state.messages.any { it.id == messageId }) {
            _uiState.value = state.copy(pendingScrollToMessageId = messageId)
            return
        }
        val currentThreadId = state.threadId.takeIf { it > 0L } ?: initialThreadId
        val existingOldestDate = if (state.hasMoreNewer) null else state.messages.firstOrNull()?.date
        val window = repository.getMessagesForThreadAround(
            threadId = currentThreadId,
            address = initialAddress,
            targetMessageId = messageId,
            targetDate = targetDate,
            existingOldestDate = existingOldestDate,
            maxContiguousNewer = MAX_CONTIGUOUS_JUMP_GAP,
            contextCount = TARGET_CONTEXT_COUNT
        )
        if (window.messages.isEmpty()) return

        val latestState = _uiState.value
        hasCommittedInitialLoad = true
        if (window.isContinuousWithLatest && !latestState.hasMoreNewer && latestState.messages.isNotEmpty()) {
            val byId = LinkedHashMap<Long, SmsMessage>(window.messages.size + latestState.messages.size)
            for (msg in window.messages) byId[msg.id] = msg
            for (msg in latestState.messages) byId.putIfAbsent(msg.id, msg)
            val merged = byId.values.sortedWith(compareBy<SmsMessage> { it.date }.thenBy { it.id })
            _uiState.value = latestState.copy(
                messages = merged,
                hasMoreOlder = window.hasMoreOlder,
                pendingScrollToMessageId = messageId
            )
        } else {
            _uiState.value = latestState.copy(
                messages = window.messages,
                hasMoreOlder = window.hasMoreOlder,
                hasMoreNewer = window.hasMoreNewer,
                pendingScrollToMessageId = messageId
            )
        }
    }

    fun openSearch(initialQuery: String = "") {
        val query = initialQuery
        _uiState.value = _uiState.value.copy(
            isSearchActive = true,
            searchQuery = query
        )
        if (query.trim().isNotEmpty()) {
            triggerInThreadSearch(query = query.trim(), debounceMs = 0L, preferredMessageId = null, autoScroll = true)
        }
    }

    fun closeSearch() {
        inThreadSearchJob?.cancel()
        inThreadSearchJob = null
        jumpToMatchJob?.cancel()
        jumpToMatchJob = null
        initialSearchPending = false
        val current = _uiState.value
        val clearInitialLoading = shouldClearInitialLoading(
            isLoading = current.isLoading,
            hasMessages = current.messages.isNotEmpty(),
            hasCommittedInitialLoad = hasCommittedInitialLoad,
            isJumpToMatchActive = false
        )
        _uiState.value = current.copy(
            isSearchActive = false,
            searchQuery = "",
            isSearchingInThread = false,
            searchMatches = emptyList(),
            activeSearchMatchIndex = -1,
            isSearchCapped = false,
            isLoadingMatchWindow = false,
            isLoading = if (clearInitialLoading) false else current.isLoading,
            pendingScrollToMessageId = null
        )
        if (clearInitialLoading) {
            updateResolvedSim(messages = _uiState.value.messages)
        } else if (current.isLoading && current.messages.isEmpty() && messagesJob?.isActive != true) {
            loadMessages()
        }
    }

    fun onSearchQueryChanged(query: String) {
        val trimmed = query.trim()
        initialSearchPending = false
        val current = _uiState.value
        if (trimmed.isEmpty()) {
            inThreadSearchJob?.cancel()
            inThreadSearchJob = null
            jumpToMatchJob?.cancel()
            jumpToMatchJob = null
            val clearInitialLoading = shouldClearInitialLoading(
                isLoading = current.isLoading,
                hasMessages = current.messages.isNotEmpty(),
                hasCommittedInitialLoad = hasCommittedInitialLoad,
                isJumpToMatchActive = false
            )
            _uiState.value = current.copy(
                searchQuery = query,
                isSearchingInThread = false,
                searchMatches = emptyList(),
                activeSearchMatchIndex = -1,
                isSearchCapped = false,
                isLoadingMatchWindow = false,
                isLoading = if (clearInitialLoading) false else current.isLoading,
                pendingScrollToMessageId = null
            )
            if (clearInitialLoading) {
                updateResolvedSim(messages = _uiState.value.messages)
            } else if (current.isLoading && current.messages.isEmpty() && messagesJob?.isActive != true) {
                loadMessages()
            }
            return
        }
        _uiState.value = current.copy(searchQuery = query)
        triggerInThreadSearch(query = trimmed, debounceMs = IN_THREAD_SEARCH_DEBOUNCE_MS, preferredMessageId = null, autoScroll = true)
    }

    fun submitSearch() {
        val state = _uiState.value
        val trimmed = state.searchQuery.trim()
        if (trimmed.isEmpty()) return
        initialSearchPending = false
        if (state.isSearchingInThread || inThreadSearchJob?.isActive == true) {
            triggerInThreadSearch(query = trimmed, debounceMs = 0L, preferredMessageId = null, autoScroll = true)
        } else if (state.searchMatches.isNotEmpty() && state.activeSearchMatchIndex in state.searchMatches.indices) {
            jumpToSearchMatch(state.activeSearchMatchIndex)
        } else {
            triggerInThreadSearch(query = trimmed, debounceMs = 0L, preferredMessageId = null, autoScroll = true)
        }
    }

    private fun triggerInThreadSearch(
        query: String,
        debounceMs: Long,
        preferredMessageId: Long?,
        autoScroll: Boolean
    ) {
        inThreadSearchJob?.cancel()
        inThreadSearchJob = null
        jumpToMatchJob?.cancel()
        jumpToMatchJob = null
        _uiState.value = _uiState.value.copy(
            isSearchingInThread = true,
            isLoadingMatchWindow = false
        )
        lateinit var launchedJob: Job
        launchedJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                val currentThreadId = _uiState.value.threadId.takeIf { it > 0L } ?: initialThreadId
                val response = repository.searchMessagesInThread(
                    threadId = currentThreadId,
                    address = initialAddress,
                    query = query
                )
                if (inThreadSearchJob !== launchedJob) return@launch
                initialSearchPending = false
                val latest = _uiState.value
                if (!latest.isSearchActive || latest.searchQuery.trim() != query) {
                    return@launch
                }
                val nextIndex = if (response.matches.isEmpty()) {
                    -1
                } else if (preferredMessageId != null) {
                    response.matches.indexOfFirst { it.messageId == preferredMessageId }.takeIf { it >= 0 } ?: 0
                } else {
                    0
                }
                _uiState.value = latest.copy(
                    isSearchingInThread = false,
                    searchMatches = response.matches,
                    activeSearchMatchIndex = nextIndex,
                    isSearchCapped = response.isCapped
                )
                if (autoScroll && nextIndex in response.matches.indices) {
                    ensureMatchVisible(response.matches[nextIndex])
                }
            } finally {
                if (inThreadSearchJob === launchedJob) {
                    inThreadSearchJob = null
                    initialSearchPending = false
                    val current = _uiState.value
                    val isJumpActive = jumpToMatchJob?.isActive == true
                    val clearInitialLoading = shouldClearInitialLoading(
                        isLoading = current.isLoading,
                        hasMessages = current.messages.isNotEmpty(),
                        hasCommittedInitialLoad = hasCommittedInitialLoad,
                        isJumpToMatchActive = isJumpActive
                    )
                    if (current.isSearchingInThread || clearInitialLoading) {
                        _uiState.value = current.copy(
                            isSearchingInThread = false,
                            isLoading = if (clearInitialLoading) false else current.isLoading
                        )
                        if (clearInitialLoading) {
                            updateResolvedSim(messages = _uiState.value.messages)
                        }
                    }
                    if (current.isLoading && !clearInitialLoading && !isJumpActive &&
                        current.messages.isEmpty() && messagesJob?.isActive != true
                    ) {
                        loadMessages()
                    }
                }
            }
        }
        inThreadSearchJob = launchedJob
        launchedJob.start()
    }

    fun goToNextOlderMatch() {
        val state = _uiState.value
        val next = state.activeSearchMatchIndex + 1
        if (next in state.searchMatches.indices) {
            jumpToSearchMatch(next)
        }
    }

    fun goToNextNewerMatch() {
        val state = _uiState.value
        val prev = state.activeSearchMatchIndex - 1
        if (prev in state.searchMatches.indices) {
            jumpToSearchMatch(prev)
        }
    }

    fun jumpToSearchMatch(index: Int) {
        val state = _uiState.value
        val match = state.searchMatches.getOrNull(index) ?: return
        initialSearchPending = false
        _uiState.value = state.copy(activeSearchMatchIndex = index)
        ensureMatchVisible(match)
    }

    private fun ensureMatchVisible(match: ThreadSearchMatch) {
        jumpToMatchJob?.cancel()
        jumpToMatchJob = null
        if (isJumpingToLatest) {
            messagesJob?.cancel()
            messagesJob = null
            isJumpingToLatest = false
        }
        val state = _uiState.value
        if (state.messages.any { it.id == match.messageId }) {
            _uiState.value = state.copy(
                isLoadingMatchWindow = false,
                pendingScrollToMessageId = match.messageId
            )
            return
        }
        olderJob?.cancel()
        olderJob = null
        lateinit var launchedJob: Job
        launchedJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            _uiState.value = _uiState.value.copy(
                isLoadingMatchWindow = true,
                isLoadingOlder = false
            )
            try {
                loadUntilMessageVisible(match.messageId, match.date)
            } finally {
                if (jumpToMatchJob === launchedJob) {
                    jumpToMatchJob = null
                    val current = _uiState.value
                    val clearInitialLoading = shouldClearInitialLoading(
                        isLoading = current.isLoading,
                        hasMessages = current.messages.isNotEmpty(),
                        hasCommittedInitialLoad = hasCommittedInitialLoad,
                        isJumpToMatchActive = false
                    )
                    _uiState.value = current.copy(
                        isLoadingMatchWindow = false,
                        isLoading = if (clearInitialLoading) false else current.isLoading
                    )
                    if (clearInitialLoading) {
                        updateResolvedSim(messages = _uiState.value.messages)
                    } else if (current.isLoading && current.messages.isEmpty() && messagesJob?.isActive != true) {
                        loadMessages()
                    }
                }
            }
        }
        jumpToMatchJob = launchedJob
        launchedJob.start()
    }

    fun consumePendingScroll() {
        if (_uiState.value.pendingScrollToMessageId != null) {
            _uiState.value = _uiState.value.copy(pendingScrollToMessageId = null)
        }
    }

    fun jumpToLatest() {
        jumpToMatchJob?.cancel()
        jumpToMatchJob = null
        olderJob?.cancel()
        olderJob = null
        messagesJob?.cancel()
        initialSearchPending = false
        isJumpingToLatest = true
        _uiState.value = _uiState.value.copy(
            isLoadingMatchWindow = true,
            isLoadingOlder = false
        )
        lateinit var launchedJob: Job
        launchedJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val currentThreadId = _uiState.value.threadId.takeIf { it > 0L } ?: initialThreadId
                val page = repository.getMessagesForThread(
                    threadId = currentThreadId,
                    address = initialAddress,
                    beforeDate = null,
                    limit = MESSAGE_PAGE_SIZE
                )
                if (jumpToMatchJob?.isActive == true) {
                    return@launch
                }
                hasCommittedInitialLoad = true
                _uiState.value = _uiState.value.copy(
                    messages = page,
                    hasMoreOlder = page.size == MESSAGE_PAGE_SIZE,
                    hasMoreNewer = false,
                    isLoading = false,
                    isLoadingMatchWindow = false,
                    isLoadingOlder = false,
                    pendingScrollToMessageId = page.lastOrNull()?.id
                )
                updateResolvedSim(messages = page)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (messagesJob === launchedJob) {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        isLoadingMatchWindow = false,
                        error = e.message ?: "Failed to load latest messages"
                    )
                }
            } finally {
                if (messagesJob === launchedJob) {
                    isJumpingToLatest = false
                    val current = _uiState.value
                    if (current.isLoadingMatchWindow && jumpToMatchJob?.isActive != true) {
                        _uiState.value = current.copy(isLoadingMatchWindow = false)
                    }
                }
            }
        }
        messagesJob = launchedJob
        launchedJob.start()
    }

    private fun mergeLatestPage(
        existing: List<SmsMessage>,
        latestPage: List<SmsMessage>
    ): List<SmsMessage> {
        if (latestPage.isEmpty()) return existing
        val latestIds = HashSet<Long>(latestPage.size)
        var minDate = Long.MAX_VALUE
        for (msg in latestPage) {
            latestIds.add(msg.id)
            if (msg.date < minDate) minDate = msg.date
        }
        val olderKept = existing.filter { it.id !in latestIds && it.date < minDate }
        if (olderKept.isEmpty()) return latestPage
        return olderKept + latestPage
    }

    fun loadSenderSettings() {
        viewModelScope.launch {
            try {
                val pref = dbHelper.getSenderPreference(initialAddress)
                val senderRules = dbHelper.getSenderRules(initialAddress)
                _uiState.value = _uiState.value.copy(
                    senderPreference = pref,
                    senderRules = senderRules
                )
                updateResolvedSim(prefSetting = pref?.preferredSubId ?: PreferredSimMode.AUTO)
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Failed to load sender settings", e)
            }
        }
    }

    fun toggleSim() {
        val current = _uiState.value
        val sims = current.availableSims
        if (sims.size <= 1) return
        val currentIndex = sims.indexOfFirst { it.subscriptionId == current.selectedSim?.subscriptionId }
        val nextIndex = if (currentIndex in sims.indices) (currentIndex + 1) % sims.size else 0
        val chosen = sims[nextIndex]
        userSelectedSubId = chosen.subscriptionId
        _uiState.value = current.copy(selectedSim = chosen)
    }

    fun selectSim(sim: SimInfo) {
        userSelectedSubId = sim.subscriptionId
        _uiState.value = _uiState.value.copy(selectedSim = sim)
    }

    fun setPreferredSim(mode: Int) {
        userSelectedSubId = null
        viewModelScope.launch {
            repository.updateSenderPreferredSubId(initialAddress, mode)
            val pref = repository.getSenderPreference(initialAddress)
            _uiState.value = _uiState.value.copy(senderPreference = pref)
            updateResolvedSim(prefSetting = mode)
        }
    }

    private fun updateResolvedSim(
        sims: List<SimInfo> = _uiState.value.availableSims,
        messages: List<SmsMessage> = _uiState.value.messages,
        prefSetting: Int = _uiState.value.senderPreference?.preferredSubId ?: PreferredSimMode.AUTO
    ) {
        val defaultSubId = repository.simRepository.getDefaultSmsSubscriptionId()
        val resolved = resolveSelectedSim(
            activeSims = sims,
            prefSetting = prefSetting,
            messages = messages,
            userSelectedSubId = userSelectedSubId,
            defaultSubId = defaultSubId,
            initialSubId = initialSubId
        )
        _uiState.value = _uiState.value.copy(
            availableSims = sims,
            selectedSim = resolved
        )
    }


    private var scheduledMessageTimerJob: Job? = null

    fun loadScheduledMessages() {
        viewModelScope.launch {
            val currentThreadId = _uiState.value.threadId.takeIf { it > 0L } ?: initialThreadId
            val list = dbHelper.getScheduledMessagesForThread(currentThreadId, initialAddress)
            _uiState.value = _uiState.value.copy(scheduledMessages = list)

            scheduledMessageTimerJob?.cancel()
            val pendingMessages = list.filter { it.status == com.miss.ga.data.model.ScheduledMessageStatus.PENDING }
            val now = System.currentTimeMillis()
            val overdue = pendingMessages.filter { it.scheduledTime <= now }

            if (overdue.isNotEmpty()) {
                ScheduledSmsManager.processOverdueMessagesAsync(getApplication())
            }

            val remainingPending = pendingMessages.filter { it.scheduledTime > now }
            val nextUpcoming = remainingPending.minByOrNull { it.scheduledTime }
            if (nextUpcoming != null) {
                val delayMs = (nextUpcoming.scheduledTime - System.currentTimeMillis()).coerceAtLeast(0L) + 500L
                scheduledMessageTimerJob = viewModelScope.launch {
                    delay(delayMs)
                    loadScheduledMessages()
                }
            }
        }
    }

    fun scheduleMessage(text: String, scheduledTimeMillis: Long, onComplete: (Boolean) -> Unit = {}) {
        if (text.isBlank()) return
        viewModelScope.launch {
            var currentThreadId = _uiState.value.threadId
            if (currentThreadId <= 0L && initialAddress.isNotBlank()) {
                val resolvedId = repository.getOrCreateThreadId(initialAddress)
                if (resolvedId > 0L) {
                    currentThreadId = resolvedId
                    _uiState.value = _uiState.value.copy(threadId = resolvedId)
                }
            }
            val subId = _uiState.value.selectedSim?.subscriptionId ?: -1
            val id = dbHelper.insertScheduledMessage(
                threadId = currentThreadId,
                address = initialAddress,
                body = text,
                scheduledTime = scheduledTimeMillis,
                subId = subId
            )
            if (id > 0L) {
                clearDraft()
                val scheduledMsg = dbHelper.getScheduledMessage(id)
                if (scheduledMsg != null) {
                    ScheduledSmsManager.schedule(getApplication(), scheduledMsg)
                }
                loadScheduledMessages()
                onComplete(true)
            } else {
                onComplete(false)
            }
        }
    }

    fun cancelScheduledMessage(scheduledId: Long) {
        if (ScheduledSmsManager.isDispatching(scheduledId)) return
        viewModelScope.launch {
            ScheduledSmsManager.cancel(getApplication(), scheduledId)
            NotificationHelper.getInstance(getApplication()).cancelScheduledSmsFailureNotification(scheduledId)
            dbHelper.deleteScheduledMessage(scheduledId)
            loadScheduledMessages()
        }
    }

    fun sendScheduledMessageNow(scheduledMessage: ScheduledMessage) {
        if (ScheduledSmsManager.isDispatching(scheduledMessage.id)) return
        viewModelScope.launch {
            ScheduledSmsManager.cancel(getApplication(), scheduledMessage.id)
            NotificationHelper.getInstance(getApplication()).cancelScheduledSmsFailureNotification(scheduledMessage.id)
            dbHelper.deleteScheduledMessage(scheduledMessage.id)
            sendMessage(scheduledMessage.body)
        }
    }

    fun rescheduleMessage(scheduledId: Long, newTimeMillis: Long) {
        if (ScheduledSmsManager.isDispatching(scheduledId)) return
        viewModelScope.launch {
            dbHelper.updateScheduledMessageTime(scheduledId, newTimeMillis)
            val updated = dbHelper.getScheduledMessage(scheduledId)
            if (updated != null) {
                ScheduledSmsManager.schedule(getApplication(), updated)
            }
            loadScheduledMessages()
        }
    }

    fun sendMessage(text: String, onComplete: (SendSmsResult) -> Unit = {}) {
        if (text.isBlank()) return

        val subIdToSend = _uiState.value.selectedSim?.subscriptionId

        if (_uiState.value.pendingDispatch != null) {
            sendPendingDispatchNow()
        }

        if (!userPreferences.undoSendEnabled) {
            executeImmediateSend(text, subIdToSend, onComplete)
            return
        }

        val delaySec = userPreferences.undoSendDelaySeconds.coerceIn(3, 5)
        val pending = PendingDispatch(
            text = text,
            subId = subIdToSend,
            totalSeconds = delaySec,
            remainingSeconds = delaySec
        )
        _uiState.value = _uiState.value.copy(pendingDispatch = pending)
        pendingOnComplete = onComplete
        clearDraft()

        dispatchJob = viewModelScope.launch {
            for (sec in delaySec downTo 1) {
                _uiState.value = _uiState.value.copy(
                    pendingDispatch = _uiState.value.pendingDispatch?.copy(remainingSeconds = sec)
                )
                delay(1000L)
            }
            val currentPending = _uiState.value.pendingDispatch
            if (currentPending != null) {
                _uiState.value = _uiState.value.copy(pendingDispatch = null)
                val callback = pendingOnComplete ?: onComplete
                pendingOnComplete = null
                executeImmediateSend(currentPending.text, currentPending.subId, callback)
            }
        }
    }

    fun undoPendingDispatch(): String? {
        dispatchJob?.cancel()
        dispatchJob = null
        val undoneText = _uiState.value.pendingDispatch?.text
        _uiState.value = _uiState.value.copy(pendingDispatch = null)
        pendingOnComplete = null
        return undoneText
    }

    fun sendPendingDispatchNow() {
        dispatchJob?.cancel()
        dispatchJob = null
        val currentPending = _uiState.value.pendingDispatch ?: return
        val callback = pendingOnComplete ?: {}
        _uiState.value = _uiState.value.copy(pendingDispatch = null)
        pendingOnComplete = null
        executeImmediateSend(currentPending.text, currentPending.subId, callback)
    }

    private fun executeImmediateSend(text: String, subId: Int?, onComplete: (SendSmsResult) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSending = true)
            val currentThreadId = _uiState.value.threadId.takeIf { it > 0L } ?: initialThreadId
            val result = repository.sendSms(initialAddress, text, subId, currentThreadId)
            _uiState.value = _uiState.value.copy(isSending = false)
            if (result.sent) {
                userSelectedSubId = null
                clearDraft()
                loadMessages(forceLatest = true)
            }
            onComplete(result)
        }
    }

    suspend fun getSavedDraft(): String? {
        val draft = dbHelper.getDraft(initialThreadId, initialAddress)
        draftMutex.withLock { persistedDraft = draft.orEmpty() }
        return draft
    }

    /**
     * Debounced so typing doesn't hit SQLite (and trigger an inbox refresh) on every keystroke.
     * Pass [immediate] when the screen is going away.
     */
    fun saveDraft(text: String, immediate: Boolean = false) {
        unsavedDraft = text
        draftJob?.cancel()
        draftJob = viewModelScope.launch {
            if (!immediate) delay(DRAFT_SAVE_DEBOUNCE_MS)
            persistDraft(text)
        }
    }

    fun clearDraft() = saveDraft("", immediate = true)

    private suspend fun persistDraft(text: String) {
        draftMutex.withLock {
            val normalized = if (text.isBlank()) "" else text
            if (normalized == persistedDraft) {
                if (unsavedDraft == text) unsavedDraft = null
                return
            }
            if (normalized.isEmpty()) {
                dbHelper.clearDraft(initialThreadId, initialAddress)
            } else {
                dbHelper.saveDraft(initialThreadId, initialAddress, normalized)
            }
            persistedDraft = normalized
            if (unsavedDraft == text) unsavedDraft = null
        }
    }

    fun toggleSpamReveal(messageId: Long, isRevealed: Boolean) {
        viewModelScope.launch {
            repository.revealSpamMessage(messageId, isRevealed)
            // Update local state in-place for instant UI responsiveness
            val updated = _uiState.value.messages.map {
                if (it.id == messageId) it.copy(isRevealed = isRevealed) else it
            }
            _uiState.value = _uiState.value.copy(messages = updated)
        }
    }

    fun markMessageNotSpam(messageId: Long) {
        viewModelScope.launch {
            repository.markMessageNotSpam(messageId)
            val updated = _uiState.value.messages.map {
                if (it.id == messageId) it.copy(isSpam = false, isRevealed = true) else it
            }
            _uiState.value = _uiState.value.copy(messages = updated)
        }
    }

    fun deleteMessage(messageId: Long) {
        viewModelScope.launch {
            val success = repository.deleteMessage(messageId)
            if (success) {
                val updated = _uiState.value.messages.filter { it.id != messageId }
                _uiState.value = _uiState.value.copy(messages = updated)
            }
        }
    }

    fun enterSelectionMode(messageId: Long) {
        selectedMessageIds.clear()
        selectedMessageIds.add(messageId)
        isSelectionMode = true
    }

    fun toggleSelectMessage(messageId: Long) {
        if (messageId in selectedMessageIds) {
            selectedMessageIds.remove(messageId)
        } else {
            selectedMessageIds.add(messageId)
        }
        isSelectionMode = selectedMessageIds.isNotEmpty()
    }

    fun clearSelection() {
        selectedMessageIds.clear()
        isSelectionMode = false
    }

    fun deleteSelectedMessages(onComplete: (Int) -> Unit = {}) {
        if (isDeletingSelection) return
        val targetIds = selectedMessageIds.toSet()
        if (targetIds.isEmpty()) return
        isDeletingSelection = true
        viewModelScope.launch {
            try {
                val successfullyDeletedIds = mutableSetOf<Long>()
                for (id in targetIds) {
                    if (repository.deleteMessage(id)) {
                        successfullyDeletedIds.add(id)
                    }
                }
                if (successfullyDeletedIds.isNotEmpty()) {
                    val updated = _uiState.value.messages.filter { it.id !in successfullyDeletedIds }
                    _uiState.value = _uiState.value.copy(messages = updated)
                }
                selectedMessageIds.removeAll(successfullyDeletedIds)
                if (selectedMessageIds.isEmpty()) {
                    isSelectionMode = false
                }
                onComplete(successfullyDeletedIds.size)
            } finally {
                isDeletingSelection = false
            }
        }
    }

    fun updateSenderDefaultAction(action: FilterAction) {
        viewModelScope.launch {
            val currentPref = _uiState.value.senderPreference ?: SenderPreference(
                address = initialAddress,
                displayName = initialContactName
            )
            val updated = currentPref.copy(
                defaultAction = action,
                isBlocked = action == FilterAction.SPAM
            )
            dbHelper.saveSenderPreference(updated)
            _uiState.value = _uiState.value.copy(senderPreference = updated)
        }
    }

    fun addSenderRule(pattern: String, isRegex: Boolean, action: FilterAction, name: String) {
        viewModelScope.launch {
            val listType = if (action == FilterAction.NORMAL) RuleListType.ALLOWLIST else RuleListType.BLOCKLIST
            val category = if (action == FilterAction.NORMAL) RuleCategory.CUSTOM_ALLOWLIST else RuleCategory.CUSTOM
            val rule = FilterRule(
                name = name.ifBlank { "Custom Rule for $initialAddress" },
                pattern = pattern,
                isRegex = isRegex,
                action = action,
                listType = listType,
                isEnabled = true,
                isPredefined = false,
                category = category,
                senderTarget = initialAddress,
                description = "Sender-specific rule"
            )
            dbHelper.insertCustomRule(rule)
            loadSenderSettings()
        }
    }

    fun loadContactDetails() {
        viewModelScope.launch {
            val detail = withContext(Dispatchers.IO) {
                repository.resolveContactDetail(initialAddress)
            }
            if (detail != null) {
                _uiState.value = _uiState.value.copy(
                    contactName = detail.name,
                    photoUri = detail.photoUri,
                    contactLookupUri = detail.lookupUri
                )
            }
        }
    }

    fun setScreenResumed(resumed: Boolean) {
        isScreenResumed = resumed
        if (resumed) {
            _uiState.value = _uiState.value.copy(
                showShamsiDate = userPreferences.showShamsiDate,
                enableDateTapShamsiToggle = userPreferences.enableDateTapShamsiToggle,
                undoSendEnabled = userPreferences.undoSendEnabled,
                undoSendDelaySeconds = userPreferences.undoSendDelaySeconds
            )
            repository.simRepository.refreshSims()
            loadContactDetails()
        }
    }

    fun toggleShamsiDate() {
        if (!_uiState.value.enableDateTapShamsiToggle) return
        val nextValue = !_uiState.value.showShamsiDate
        userPreferences.showShamsiDate = nextValue
        _uiState.value = _uiState.value.copy(
            showShamsiDate = nextValue
        )
    }

    fun hasPhoneStatePermission(): Boolean = repository.simRepository.hasPhoneStatePermission()

    fun isMultiSimSupported(): Boolean = repository.simRepository.isMultiSimSupported()

    fun refreshSims() {
        repository.simRepository.refreshSims()
    }

    fun loadTabs() {
        viewModelScope.launch {
            val allTabs = repository.getAllTabs()
            val senderTabs = repository.getTabsForSender(initialAddress)
            _uiState.value = _uiState.value.copy(
                availableTabs = allTabs,
                senderTabIds = senderTabs.map { it.id }.toSet()
            )
        }
    }

    fun toggleSenderTab(tabId: Long, enable: Boolean) {
        viewModelScope.launch {
            if (enable) {
                repository.addSendersToTab(tabId, listOf(initialAddress))
            } else {
                repository.removeSendersFromTab(tabId, listOf(initialAddress))
            }
            loadTabs()
        }
    }

    fun createTabWithCurrentSender(name: String, onCreated: (Long) -> Unit = {}) {
        viewModelScope.launch {
            val id = repository.createTab(name, listOf(initialAddress))
            if (id != -1L) {
                loadTabs()
                onCreated(id)
            }
        }
    }

    private fun registerSmsContentObserver() {
        val resolver = getApplication<Application>().contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scheduleReload()
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                scheduleReload()
            }
        }
        try {
            resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
            smsContentObserver = observer
        } catch (e: Exception) {
            Log.e("ChatViewModel", "Failed to register SMS observer", e)
        }
    }

    private fun scheduleReload() {
        observerDebounceJob?.cancel()
        observerDebounceJob = viewModelScope.launch {
            delay(SMS_OBSERVER_DEBOUNCE_MS)
            loadMessages()
            loadScheduledMessages()
        }
    }

    override fun onCleared() {
        observerDebounceJob?.cancel()
        scheduledMessageTimerJob?.cancel()
        dispatchJob?.cancel()
        val pending = _uiState.value.pendingDispatch
        val unsaved = unsavedDraft
        if (pending != null || unsaved != null) {
            CoroutineScope(Dispatchers.IO).launch {
                if (unsaved != null) persistDraft(unsaved)
                if (pending != null) {
                    val currentThreadId = _uiState.value.threadId.takeIf { it > 0L } ?: initialThreadId
                    repository.sendSms(initialAddress, pending.text, pending.subId, currentThreadId)
                }
            }
        }
        val observer = smsContentObserver
        if (observer != null) {
            try {
                getApplication<Application>().contentResolver.unregisterContentObserver(observer)
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to unregister SMS observer", e)
            }
            smsContentObserver = null
        }
        super.onCleared()
    }

    companion object {
        private const val MESSAGE_PAGE_SIZE = 100
        private const val MAX_CONTIGUOUS_JUMP_GAP = 1500
        private const val TARGET_CONTEXT_COUNT = 50
        private const val IN_THREAD_SEARCH_DEBOUNCE_MS = 150L
        private const val SMS_OBSERVER_DEBOUNCE_MS = 400L
        private const val DRAFT_SAVE_DEBOUNCE_MS = 600L

        internal fun shouldYieldToMatchWindow(
            forceLatest: Boolean,
            isJumpToMatchActive: Boolean,
            hasMoreNewer: Boolean,
            hasMessages: Boolean
        ): Boolean {
            if (forceLatest) return false
            if (isJumpToMatchActive) return true
            return hasMoreNewer && hasMessages
        }

        internal fun shouldCancelExistingMessagesLoad(
            forceLatest: Boolean,
            isJumpingToLatest: Boolean,
            isExistingActive: Boolean
        ): Boolean {
            if (forceLatest) return true
            return !(isJumpingToLatest && isExistingActive)
        }

        internal fun shouldClearInitialLoading(
            isLoading: Boolean,
            hasMessages: Boolean,
            hasCommittedInitialLoad: Boolean,
            isJumpToMatchActive: Boolean
        ): Boolean {
            if (!isLoading || isJumpToMatchActive) return false
            return hasMessages || hasCommittedInitialLoad
        }

        internal fun shouldKeepInitialLoading(
            forceLatest: Boolean,
            initialMessageId: Long?,
            initialSearchPending: Boolean,
            isJumpToMatchActive: Boolean
        ): Boolean {
            if (forceLatest) return false
            if (isJumpToMatchActive) return true
            return initialMessageId == null && initialSearchPending
        }

        internal fun resolveEffectiveHighlightId(
            isSearchActive: Boolean,
            activeSearchMatchMessageId: Long?,
            highlightedMessageId: Long?
        ): Long? = if (isSearchActive) activeSearchMatchMessageId else highlightedMessageId

        fun resolveSelectedSim(
            activeSims: List<SimInfo>,
            prefSetting: Int,
            messages: List<SmsMessage>,
            userSelectedSubId: Int?,
            defaultSubId: Int,
            initialSubId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        ): SimInfo? {
            if (activeSims.isEmpty()) return null
            if (activeSims.size == 1) return activeSims.first()

            // 1. If user manually toggled/selected a SIM in this conversation session, retain it (if still active)
            if (userSelectedSubId != null) {
                val matched = activeSims.find { it.subscriptionId == userSelectedSubId }
                if (matched != null) return matched
            }

            // 2. Explicit SIM preference configured for this sender (>= 0)
            if (prefSetting >= 0) {
                val matched = activeSims.find { it.subscriptionId == prefSetting }
                if (matched != null) return matched
            }

            // 3. System default SIM preference
            if (prefSetting == PreferredSimMode.SYSTEM_DEFAULT) {
                val matched = activeSims.find { it.subscriptionId == defaultSubId }
                if (matched != null) return matched
            }

            // 4. AUTO (default): answering should happen with the same SIM card the message was received on (or sent on)
            val latestMessageWithSim = messages.lastOrNull { msg ->
                msg.subId >= 0 && activeSims.any { it.subscriptionId == msg.subId }
            }
            if (latestMessageWithSim != null) {
                val matched = activeSims.find { it.subscriptionId == latestMessageWithSim.subId }
                if (matched != null) return matched
            }

            // If messages are not yet loaded or have no SIM, check initialSubId if valid and active
            if (initialSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && initialSubId >= 0) {
                val matched = activeSims.find { it.subscriptionId == initialSubId }
                if (matched != null) return matched
            }

            // Fallback to system default SMS subId or first active SIM
            return activeSims.find { it.subscriptionId == defaultSubId } ?: activeSims.first()
        }
    }
}
