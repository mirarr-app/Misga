package com.miss.ga.ui.viewmodel

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.miss.ga.data.db.MisgaDatabaseHelper
import com.miss.ga.data.model.ConversationThread
import com.miss.ga.data.model.SearchFilter
import com.miss.ga.data.model.SearchMessageResult
import com.miss.ga.data.model.SenderTab
import com.miss.ga.data.model.SimInfo
import com.miss.ga.data.repository.SmsRepository
import com.miss.ga.data.util.AppPreferences
import com.miss.ga.data.util.PhoneNumberKeys
import com.miss.ga.data.util.SearchTextUtils
import com.miss.ga.data.util.UserPreferences
import com.miss.ga.engine.OtpExtractor
import com.miss.ga.ui.util.LinkUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

data class ConversationsUiState(
    val isLoading: Boolean = true,
    val isSearching: Boolean = false,
    val threads: List<ConversationThread> = emptyList(),
    val filteredThreads: List<ConversationThread> = emptyList(),
    val matchingMessages: List<SearchMessageResult> = emptyList(),
    val searchQuery: String = "",
    val searchFilter: SearchFilter = SearchFilter.ALL,
    val isSearchCapped: Boolean = false,
    val isSearchFocused: Boolean = false,
    val recentSearches: List<String> = emptyList(),
    val showContactsOnly: Boolean = false,
    val isDefaultSmsApp: Boolean = false,
    val hasSmsPermission: Boolean = true,
    val error: String? = null,
    val tabs: List<SenderTab> = emptyList(),
    val selectedTabId: Long? = null,
    val availableSims: List<SimInfo> = emptyList(),
    val selectedSimFilterSubId: Int? = null,
    val enableDateTapShamsiToggle: Boolean = true,
    val showNotificationDeleteAction: Boolean = false,
    val showTabs: Boolean = true,
    val showSimFilter: Boolean = true,
    val noSpamForContacts: Boolean = false,
    val blockedMutedCount: Int = 0,
    val undoSendEnabled: Boolean = false,
    val undoSendDelaySeconds: Int = 4,
    val enableSwipeGestures: Boolean = true
)

class ConversationsViewModel(
    application: Application,
    private val userPreferences: UserPreferences
) : AndroidViewModel(application) {

    constructor(application: Application) : this(application, AppPreferences(application))

    private val repository = SmsRepository(application, userPreferences)
    private val dbHelper = MisgaDatabaseHelper.getInstance(application)
    private var searchJob: Job? = null
    private var rawMatchingMessages: List<SearchMessageResult> = emptyList()
    private var loadJob: Job? = null
    private var defaultSmsCheckJob: Job? = null
    private var observerDebounceJob: Job? = null
    private var lastLoadFinishedAt = 0L
    private var smsContentObserver: ContentObserver? = null

    private val _uiState = MutableStateFlow(
        ConversationsUiState(
            showContactsOnly = userPreferences.showContactsOnly,
            recentSearches = userPreferences.recentSearches,
            enableDateTapShamsiToggle = userPreferences.enableDateTapShamsiToggle,
            showNotificationDeleteAction = userPreferences.showNotificationDeleteAction,
            showTabs = userPreferences.showTabs,
            showSimFilter = userPreferences.showSimFilter,
            noSpamForContacts = userPreferences.noSpamForContacts,
            undoSendEnabled = userPreferences.undoSendEnabled,
            undoSendDelaySeconds = userPreferences.undoSendDelaySeconds,
            enableSwipeGestures = userPreferences.enableSwipeGestures
        )
    )
    val uiState: StateFlow<ConversationsUiState> = _uiState.asStateFlow()

    val selectedThreadIds = mutableStateSetOf<Long>()
    var isSelectionMode by mutableStateOf(false)
        private set

    init {
        registerSmsContentObserver()
        loadTabs()
        loadThreads()
        loadBlockedMutedCount()
        viewModelScope.launch {
            dbHelper.rulesChanged.drop(1).collect { loadThreads(silent = true, force = true) }
        }
        viewModelScope.launch {
            dbHelper.prefsChanged.drop(1).collect {
                loadThreads(silent = true, force = true)
                loadBlockedMutedCount()
            }
        }
        viewModelScope.launch {
            dbHelper.spamMetaChanged.drop(1).collect { loadThreads(silent = true, force = true) }
        }
        viewModelScope.launch {
            dbHelper.tabsChanged.collect { loadTabs() }
        }
        viewModelScope.launch {
            dbHelper.draftsChanged.drop(1).collectLatest {
                delay(DRAFTS_REFRESH_DEBOUNCE_MS)
                refreshDrafts()
            }
        }
        viewModelScope.launch {
            repository.simRepository.observeActiveSims().collect { sims ->
                val current = _uiState.value
                val validFilter = if (current.selectedSimFilterSubId != null && sims.any { it.subscriptionId == current.selectedSimFilterSubId }) {
                    current.selectedSimFilterSubId
                } else {
                    null
                }
                val filtered = filterThreads(
                    threads = current.threads,
                    query = current.searchQuery.trim(),
                    selectedTabId = current.selectedTabId,
                    tabs = current.tabs,
                    selectedSimFilterSubId = validFilter,
                    showTabs = current.showTabs,
                    showSimFilter = current.showSimFilter,
                    searchFilter = current.searchFilter
                )
                val filteredMessages = filterMatchingMessages(
                    messages = rawMatchingMessages,
                    selectedTabId = current.selectedTabId,
                    tabs = current.tabs,
                    selectedSimFilterSubId = validFilter,
                    showTabs = current.showTabs,
                    showSimFilter = current.showSimFilter,
                    showContactsOnly = current.showContactsOnly,
                    searchFilter = current.searchFilter
                )
                _uiState.value = current.copy(
                    availableSims = sims,
                    selectedSimFilterSubId = validFilter,
                    filteredThreads = filtered,
                    matchingMessages = filteredMessages
                )
            }
        }
    }

    fun onInboxResumed() {
        _uiState.value = _uiState.value.copy(
            enableDateTapShamsiToggle = userPreferences.enableDateTapShamsiToggle,
            showNotificationDeleteAction = userPreferences.showNotificationDeleteAction,
            showTabs = userPreferences.showTabs,
            showSimFilter = userPreferences.showSimFilter,
            noSpamForContacts = userPreferences.noSpamForContacts,
            undoSendEnabled = userPreferences.undoSendEnabled,
            undoSendDelaySeconds = userPreferences.undoSendDelaySeconds,
            enableSwipeGestures = userPreferences.enableSwipeGestures
        )
        repository.invalidateLookupCaches()
        repository.simRepository.refreshSims()
        checkDefaultSmsStatus()
        loadTabs()
        loadThreads(silent = true, force = true)
    }

    fun clearUnreadForThread(threadId: Long, address: String = "") {
        val current = _uiState.value
        fun matches(thread: ConversationThread): Boolean {
            return (threadId > 0 && thread.threadId == threadId) ||
                (address.isNotBlank() && PhoneNumberKeys.canonical(thread.address) == PhoneNumberKeys.canonical(address))
        }
        val updatedThreads = current.threads.map { thread ->
            if (matches(thread) && (thread.unreadCount > 0 || thread.isUnreadSpam || thread.isMarkedUnread)) {
                thread.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
            } else {
                thread
            }
        }
        if (updatedThreads != current.threads) {
            _uiState.value = current.copy(
                threads = updatedThreads,
                filteredThreads = current.filteredThreads.map { thread ->
                    if (matches(thread) && (thread.unreadCount > 0 || thread.isUnreadSpam || thread.isMarkedUnread)) {
                        thread.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
                    } else {
                        thread
                    }
                }
            )
        }
        viewModelScope.launch {
            repository.markThreadRead(threadId, address)
            if (updatedThreads != current.threads) {
                repository.saveCachedThreads(updatedThreads)
            }
        }
    }

    fun loadThreads(silent: Boolean = false, force: Boolean = false) {
        val hasPermission = ContextCompat.checkSelfPermission(
            getApplication<Application>(),
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            _uiState.value = _uiState.value.copy(
                hasSmsPermission = false,
                isLoading = false,
                error = SMS_PERMISSION_ERROR
            )
            return
        }
        val permissionError = _uiState.value.error == SMS_PERMISSION_ERROR
        if (!_uiState.value.hasSmsPermission || permissionError) {
            _uiState.value = _uiState.value.copy(
                hasSmsPermission = true,
                error = if (permissionError) null else _uiState.value.error
            )
        }

        if (!force && silent) {
            val elapsed = System.currentTimeMillis() - lastLoadFinishedAt
            if (lastLoadFinishedAt > 0L && elapsed < SILENT_LOAD_MIN_INTERVAL_MS) {
                return
            }
        }
        if (loadJob?.isActive == true) {
            if (silent && !force) return
            loadJob?.cancel()
        }
        loadJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isDefaultSmsApp = repository.isDefaultSmsApp()
            )

            val cached = try {
                repository.getCachedThreads()
            } catch (e: Exception) {
                emptyList()
            }
            val preLoadState = _uiState.value
            val query = preLoadState.searchQuery.trim()
            if (cached.isNotEmpty() && preLoadState.threads.isEmpty()) {
                _uiState.value = preLoadState.copy(
                    isLoading = false,
                    threads = cached,
                    filteredThreads = filterThreads(cached, query, preLoadState)
                )
            } else {
                val showLoading = !silent && preLoadState.threads.isEmpty()
                if (showLoading) {
                    _uiState.value = preLoadState.copy(isLoading = true)
                }
            }

            try {
                val threads = repository.getThreads()
                val afterLoadState = _uiState.value
                val currentQuery = afterLoadState.searchQuery.trim()
                val currentFilter = afterLoadState.searchFilter
                _uiState.value = afterLoadState.copy(
                    isLoading = false,
                    threads = threads,
                    filteredThreads = filterThreads(threads, currentQuery, afterLoadState),
                    error = null
                )
                lastLoadFinishedAt = System.currentTimeMillis()
                val shouldSearch = currentQuery.length >= SEARCH_MIN_QUERY_LENGTH || currentFilter != SearchFilter.ALL
                if (shouldSearch) {
                    if (searchJob?.isActive != true) {
                        val response = repository.searchMessages(currentQuery, currentFilter)
                        // Guard against stale results if the user changed query/filter or started a fresher search mid-load
                        val latest = _uiState.value
                        if (searchJob?.isActive != true && latest.searchQuery.trim() == currentQuery && latest.searchFilter == currentFilter) {
                            rawMatchingMessages = response.results
                            _uiState.value = latest.copy(
                                matchingMessages = filterMatchingMessages(response.results, latest),
                                isSearchCapped = response.isCapped,
                                isSearching = false
                            )
                        }
                    }
                } else {
                    rawMatchingMessages = emptyList()
                    _uiState.value = _uiState.value.copy(
                        matchingMessages = emptyList(),
                        isSearchCapped = false,
                        isSearching = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.message ?: "Failed to load messages"
                )
            }
        }
    }

    private fun scheduleSilentReload() {
        observerDebounceJob?.cancel()
        observerDebounceJob = viewModelScope.launch {
            delay(SMS_OBSERVER_DEBOUNCE_MS)
            loadThreads(silent = true, force = true)
        }
    }

    private fun registerSmsContentObserver() {
        val resolver = getApplication<Application>().contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scheduleSilentReload()
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                scheduleSilentReload()
            }
        }
        try {
            resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
            smsContentObserver = observer
        } catch (e: Exception) {
            Log.e("ConversationsViewModel", "Failed to register SMS observer", e)
            return
        }
        try {
            resolver.registerContentObserver(Telephony.Threads.CONTENT_URI, true, observer)
        } catch (e: Exception) {
            Log.e("ConversationsViewModel", "Failed to register threads observer", e)
        }
    }

    override fun onCleared() {
        observerDebounceJob?.cancel()
        val observer = smsContentObserver
        if (observer != null) {
            try {
                getApplication<Application>().contentResolver.unregisterContentObserver(observer)
            } catch (e: Exception) {
                Log.e("ConversationsViewModel", "Failed to unregister SMS observer", e)
            }
            smsContentObserver = null
        }
        super.onCleared()
    }

    /** Patches draft previews in place; a full [loadThreads] is far too heavy for this. */
    private suspend fun refreshDrafts() {
        val draftsById = dbHelper.getAllDrafts()
        val draftsByAddress = dbHelper.getAllDraftsByAddress()
        val current = _uiState.value
        val withDraft: (ConversationThread) -> ConversationThread = { thread ->
            val draft = draftsById[thread.threadId]
                ?: draftsByAddress[PhoneNumberKeys.canonical(thread.address)]
            if (draft == thread.draft) thread else thread.copy(draft = draft)
        }
        val updatedThreads = current.threads.map(withDraft)
        if (updatedThreads == current.threads) return
        _uiState.value = current.copy(
            threads = updatedThreads,
            filteredThreads = current.filteredThreads.map(withDraft)
        )
        repository.saveCachedThreads(updatedThreads)
    }

    private fun loadBlockedMutedCount() {
        viewModelScope.launch {
            val count = dbHelper.getBlockedAndMutedSenderPreferences().size
            _uiState.value = _uiState.value.copy(blockedMutedCount = count)
        }
    }

    private fun addressMatchesTab(address: String, tab: SenderTab): Boolean {
        if (tab.senderAddresses.isEmpty()) return false
        val canonical = PhoneNumberKeys.canonical(address)
        if (canonical in tab.senderAddresses) return true
        val keys = PhoneNumberKeys.keys(address)
        return keys.any { it in tab.senderAddresses }
    }

    private fun threadMatchesTab(thread: ConversationThread, tab: SenderTab): Boolean =
        addressMatchesTab(thread.address, tab)

    private fun filterThreads(
        threads: List<ConversationThread>,
        query: String,
        state: ConversationsUiState
    ): List<ConversationThread> = filterThreads(
        threads = threads,
        query = query,
        selectedTabId = state.selectedTabId,
        tabs = state.tabs,
        selectedSimFilterSubId = state.selectedSimFilterSubId,
        showTabs = state.showTabs,
        showSimFilter = state.showSimFilter,
        searchFilter = state.searchFilter
    )

    private fun filterThreads(
        threads: List<ConversationThread>,
        query: String,
        selectedTabId: Long? = _uiState.value.selectedTabId,
        tabs: List<SenderTab> = _uiState.value.tabs,
        selectedSimFilterSubId: Int? = _uiState.value.selectedSimFilterSubId,
        showTabs: Boolean = _uiState.value.showTabs,
        showSimFilter: Boolean = _uiState.value.showSimFilter,
        searchFilter: SearchFilter = _uiState.value.searchFilter
    ): List<ConversationThread> {
        val tab = if (showTabs && selectedTabId != null) tabs.find { it.id == selectedTabId } else null
        val tabFiltered = if (tab != null) {
            threads.filter { threadMatchesTab(it, tab) }
        } else {
            threads
        }
        val effectiveSubId = if (showSimFilter) selectedSimFilterSubId else null
        val simFiltered = if (effectiveSubId != null) {
            tabFiltered.filter { it.subId == effectiveSubId }
        } else {
            tabFiltered
        }
        val filterScoped = when (searchFilter) {
            SearchFilter.ALL -> simFiltered
            SearchFilter.UNREAD -> simFiltered.filter { it.isUnread }
            SearchFilter.CONTACTS -> simFiltered.filter { it.isContact }
            SearchFilter.SPAM -> simFiltered.filter { it.hasSpam || it.isLastReceivedSpam }
            // Message-level filters focus on individual matching messages rather than thread snippets
            SearchFilter.OTP, SearchFilter.LINKS, SearchFilter.SENT -> emptyList()
        }
        if (query.isBlank()) return filterScoped
        val queryDigits = PhoneNumberKeys.digitsOnly(query)
        val phoneKeys = if (queryDigits.length >= 4 && query.none { it.isLetter() }) {
            PhoneNumberKeys.keys(queryDigits).filter { it.length >= 4 }
        } else {
            emptyList()
        }
        return filterScoped.filter { thread ->
            val phoneMatch = phoneKeys.isNotEmpty() && PhoneNumberKeys.digitsOnly(thread.address).let { addrDigits ->
                phoneKeys.any { key -> addrDigits.contains(key) }
            }
            (thread.contactName != null && SearchTextUtils.containsNormalized(thread.contactName, query)) ||
                SearchTextUtils.containsNormalized(thread.address, query) ||
                SearchTextUtils.containsNormalized(PhoneNumberKeys.canonical(thread.address), query) ||
                phoneMatch ||
                SearchTextUtils.containsNormalized(thread.snippet, query) ||
                (!thread.draft.isNullOrBlank() && SearchTextUtils.containsNormalized(thread.draft, query))
        }
    }

    private fun filterMatchingMessages(
        messages: List<SearchMessageResult>,
        state: ConversationsUiState
    ): List<SearchMessageResult> = filterMatchingMessages(
        messages = messages,
        selectedTabId = state.selectedTabId,
        tabs = state.tabs,
        selectedSimFilterSubId = state.selectedSimFilterSubId,
        showTabs = state.showTabs,
        showSimFilter = state.showSimFilter,
        showContactsOnly = state.showContactsOnly,
        searchFilter = state.searchFilter
    )

    private fun filterMatchingMessages(
        messages: List<SearchMessageResult>,
        selectedTabId: Long?,
        tabs: List<SenderTab>,
        selectedSimFilterSubId: Int?,
        showTabs: Boolean,
        showSimFilter: Boolean,
        showContactsOnly: Boolean,
        searchFilter: SearchFilter
    ): List<SearchMessageResult> {
        if (messages.isEmpty()) return emptyList()
        val tab = if (showTabs && selectedTabId != null) tabs.find { it.id == selectedTabId } else null
        val effectiveSubId = if (showSimFilter) selectedSimFilterSubId else null

        return messages.filter { msg ->
            if (tab != null && !addressMatchesTab(msg.address, tab)) return@filter false
            if (effectiveSubId != null && msg.subId != effectiveSubId) return@filter false
            if (showContactsOnly && msg.contactName.isNullOrBlank()) return@filter false
            when (searchFilter) {
                SearchFilter.ALL -> true
                SearchFilter.UNREAD -> msg.isUnread
                SearchFilter.CONTACTS -> !msg.contactName.isNullOrBlank()
                SearchFilter.OTP -> OtpExtractor.extractOtp(msg.body) != null
                SearchFilter.LINKS -> LinkUtils.extractLinks(msg.body).isNotEmpty()
                SearchFilter.SENT -> msg.isSent
                SearchFilter.SPAM -> msg.isSpam
            }
        }
    }

    fun selectSimFilter(subId: Int?) {
        val current = _uiState.value
        if (current.selectedSimFilterSubId == subId) return
        val nextState = current.copy(selectedSimFilterSubId = subId)
        _uiState.value = nextState.copy(
            filteredThreads = filterThreads(
                threads = current.threads,
                query = current.searchQuery.trim(),
                selectedTabId = current.selectedTabId,
                tabs = current.tabs,
                selectedSimFilterSubId = subId
            ),
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
    }

    fun setSearchFocused(focused: Boolean) {
        if (_uiState.value.isSearchFocused == focused) return
        _uiState.value = _uiState.value.copy(isSearchFocused = focused)
    }

    fun clearSearch() {
        searchJob?.cancel()
        rawMatchingMessages = emptyList()
        val current = _uiState.value
        _uiState.value = current.copy(
            searchQuery = "",
            searchFilter = SearchFilter.ALL,
            isSearchFocused = false,
            isSearching = false,
            isSearchCapped = false,
            matchingMessages = emptyList(),
            filteredThreads = filterThreads(
                threads = current.threads,
                query = "",
                searchFilter = SearchFilter.ALL
            )
        )
    }

    fun clearSearchScope() {
        val current = _uiState.value
        val nextState = current.copy(
            selectedTabId = null,
            selectedSimFilterSubId = null
        )
        _uiState.value = nextState.copy(
            filteredThreads = filterThreads(
                threads = current.threads,
                query = current.searchQuery.trim(),
                selectedTabId = null,
                selectedSimFilterSubId = null
            ),
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
    }

    fun setSearchFilter(filter: SearchFilter) {
        val current = _uiState.value
        if (current.searchFilter == filter) return
        val nextState = current.copy(searchFilter = filter)
        _uiState.value = nextState.copy(
            filteredThreads = filterThreads(
                threads = current.threads,
                query = current.searchQuery.trim(),
                searchFilter = filter
            ),
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
        triggerMessageSearch(query = current.searchQuery.trim(), filter = filter, debounceMs = 0L)
    }

    fun submitSearchQuery(query: String = _uiState.value.searchQuery) {
        val trimmed = query.trim()
        val current = _uiState.value
        if (query != current.searchQuery) {
            _uiState.value = current.copy(
                searchQuery = query,
                filteredThreads = filterThreads(current.threads, trimmed)
            )
        }
        if (trimmed.length >= SEARCH_MIN_QUERY_LENGTH) {
            recordRecentSearch(trimmed)
        }
        triggerMessageSearch(query = trimmed, filter = _uiState.value.searchFilter, debounceMs = 0L)
    }

    fun recordRecentSearch(query: String) {
        val updated = SearchTextUtils.addRecentSearch(_uiState.value.recentSearches, query)
        if (updated == _uiState.value.recentSearches) return
        userPreferences.recentSearches = updated
        _uiState.value = _uiState.value.copy(recentSearches = updated)
    }

    fun removeRecentSearch(query: String) {
        val normTarget = SearchTextUtils.normalize(query)
        val updated = _uiState.value.recentSearches.filter { SearchTextUtils.normalize(it) != normTarget }
        userPreferences.recentSearches = updated
        _uiState.value = _uiState.value.copy(recentSearches = updated)
    }

    fun clearRecentSearches() {
        userPreferences.recentSearches = emptyList()
        _uiState.value = _uiState.value.copy(recentSearches = emptyList())
    }

    fun onSearchQueryChanged(query: String) {
        val trimmed = query.trim()
        val current = _uiState.value
        val filtered = filterThreads(current.threads, trimmed)
        val shouldSearchMessages = trimmed.length >= SEARCH_MIN_QUERY_LENGTH || current.searchFilter != SearchFilter.ALL

        if (!shouldSearchMessages) {
            searchJob?.cancel()
            rawMatchingMessages = emptyList()
            _uiState.value = current.copy(
                searchQuery = query,
                filteredThreads = filtered,
                matchingMessages = emptyList(),
                isSearchCapped = false,
                isSearching = false
            )
            return
        }

        _uiState.value = current.copy(
            searchQuery = query,
            filteredThreads = filtered,
            isSearching = true
        )
        triggerMessageSearch(query = trimmed, filter = current.searchFilter, debounceMs = SEARCH_DEBOUNCE_MS)
    }

    private fun triggerMessageSearch(query: String, filter: SearchFilter, debounceMs: Long) {
        searchJob?.cancel()
        val shouldSearchMessages = query.length >= SEARCH_MIN_QUERY_LENGTH || filter != SearchFilter.ALL
        if (!shouldSearchMessages) {
            rawMatchingMessages = emptyList()
            _uiState.value = _uiState.value.copy(
                matchingMessages = emptyList(),
                isSearchCapped = false,
                isSearching = false
            )
            return
        }
        _uiState.value = _uiState.value.copy(isSearching = true)
        searchJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val response = repository.searchMessages(query = query, filter = filter)
            val latest = _uiState.value
            if (latest.searchQuery.trim() != query || latest.searchFilter != filter) {
                return@launch
            }
            rawMatchingMessages = response.results
            _uiState.value = latest.copy(
                matchingMessages = filterMatchingMessages(response.results, latest),
                isSearchCapped = response.isCapped,
                isSearching = false
            )
        }
    }

    fun toggleContactsOnly() {
        val current = _uiState.value
        val nextValue = !current.showContactsOnly
        userPreferences.showContactsOnly = nextValue
        val nextState = current.copy(showContactsOnly = nextValue)
        _uiState.value = nextState.copy(
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
    }

    fun setDateTapShamsiEnabled(enabled: Boolean) {
        userPreferences.enableDateTapShamsiToggle = enabled
        _uiState.value = _uiState.value.copy(
            enableDateTapShamsiToggle = enabled
        )
    }

    fun setNotificationDeleteActionEnabled(enabled: Boolean) {
        userPreferences.showNotificationDeleteAction = enabled
        _uiState.value = _uiState.value.copy(
            showNotificationDeleteAction = enabled
        )
    }

    fun setShowTabsEnabled(enabled: Boolean) {
        userPreferences.showTabs = enabled
        val current = _uiState.value
        val nextState = current.copy(showTabs = enabled)
        _uiState.value = nextState.copy(
            filteredThreads = filterThreads(
                threads = current.threads,
                query = current.searchQuery.trim(),
                selectedTabId = current.selectedTabId,
                tabs = current.tabs,
                selectedSimFilterSubId = current.selectedSimFilterSubId,
                showTabs = enabled,
                showSimFilter = current.showSimFilter
            ),
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
    }

    fun setShowSimFilterEnabled(enabled: Boolean) {
        userPreferences.showSimFilter = enabled
        val current = _uiState.value
        val nextState = current.copy(showSimFilter = enabled)
        _uiState.value = nextState.copy(
            filteredThreads = filterThreads(
                threads = current.threads,
                query = current.searchQuery.trim(),
                selectedTabId = current.selectedTabId,
                tabs = current.tabs,
                selectedSimFilterSubId = current.selectedSimFilterSubId,
                showTabs = current.showTabs,
                showSimFilter = enabled
            ),
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
    }

    fun setNoSpamForContactsEnabled(enabled: Boolean) {
        userPreferences.noSpamForContacts = enabled
        _uiState.value = _uiState.value.copy(noSpamForContacts = enabled)
        loadThreads(silent = true, force = true)
    }

    fun setUndoSendEnabled(enabled: Boolean) {
        userPreferences.undoSendEnabled = enabled
        _uiState.value = _uiState.value.copy(undoSendEnabled = enabled)
    }

    fun setUndoSendDelaySeconds(seconds: Int) {
        val clamped = seconds.coerceIn(3, 5)
        userPreferences.undoSendDelaySeconds = clamped
        _uiState.value = _uiState.value.copy(undoSendDelaySeconds = clamped)
    }

    fun setSwipeGesturesEnabled(enabled: Boolean) {
        userPreferences.enableSwipeGestures = enabled
        _uiState.value = _uiState.value.copy(enableSwipeGestures = enabled)
    }

    fun checkDefaultSmsStatus() {
        _uiState.value = _uiState.value.copy(isDefaultSmsApp = repository.isDefaultSmsApp())
    }

    fun refreshDefaultSmsStatus() {
        defaultSmsCheckJob?.cancel()
        checkDefaultSmsStatus()
        if (_uiState.value.isDefaultSmsApp) return
        defaultSmsCheckJob = viewModelScope.launch {
            repeat(10) {
                delay(250)
                checkDefaultSmsStatus()
                if (_uiState.value.isDefaultSmsApp) return@launch
            }
        }
    }

    fun enterSelectionMode(threadId: Long) {
        selectedThreadIds.clear()
        selectedThreadIds.add(threadId)
        isSelectionMode = true
    }

    fun toggleSelectThread(threadId: Long) {
        if (threadId in selectedThreadIds) {
            selectedThreadIds.remove(threadId)
        } else {
            selectedThreadIds.add(threadId)
        }
        isSelectionMode = selectedThreadIds.isNotEmpty()
    }

    fun selectAllThreads() {
        val visibleThreads = if (_uiState.value.showContactsOnly) {
            _uiState.value.filteredThreads.filter { it.isContact }
        } else {
            _uiState.value.filteredThreads
        }
        val allFilteredIds = visibleThreads.map { it.threadId }
        val allSelected = selectedThreadIds.containsAll(allFilteredIds) && allFilteredIds.isNotEmpty()
        if (allSelected) {
            selectedThreadIds.clear()
            isSelectionMode = false
        } else {
            selectedThreadIds.clear()
            selectedThreadIds.addAll(allFilteredIds)
            isSelectionMode = true
        }
    }

    fun clearSelection() {
        selectedThreadIds.clear()
        isSelectionMode = false
    }

    fun deleteSelectedConversations(onComplete: (Int) -> Unit = {}) {
        val targetIds = selectedThreadIds.toSet()
        if (targetIds.isEmpty()) return

        viewModelScope.launch {
            val count = targetIds.size
            val success = repository.deleteThreads(targetIds)
            if (!success) {
                _uiState.value = _uiState.value.copy(
                    error = "Failed to delete conversations"
                )
                onComplete(0)
                return@launch
            }
            val updatedThreads = _uiState.value.threads.filter { it.threadId !in targetIds }
            val updatedFiltered = _uiState.value.filteredThreads.filter { it.threadId !in targetIds }
            rawMatchingMessages = rawMatchingMessages.filter { it.threadId !in targetIds }
            val updatedMessages = _uiState.value.matchingMessages.filter { it.threadId !in targetIds }
            selectedThreadIds.clear()
            isSelectionMode = false
            _uiState.value = _uiState.value.copy(
                threads = updatedThreads,
                filteredThreads = updatedFiltered,
                matchingMessages = updatedMessages,
                error = null
            )
            repository.saveCachedThreads(updatedThreads)
            onComplete(count)
        }
    }

    fun markSelectedConversationsRead(onComplete: (Int) -> Unit = {}) {
        val targetIds = selectedThreadIds.toSet()
        if (targetIds.isEmpty()) return

        viewModelScope.launch {
            val count = targetIds.size
            val updatedThreads = _uiState.value.threads.map {
                if (it.threadId in targetIds) {
                    it.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
                } else {
                    it
                }
            }
            _uiState.value = _uiState.value.copy(
                threads = updatedThreads,
                filteredThreads = _uiState.value.filteredThreads.map {
                    if (it.threadId in targetIds) {
                        it.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
                    } else {
                        it
                    }
                }
            )
            repository.markThreadsRead(targetIds)
            clearSelection()
            loadThreads(silent = true, force = true)
            onComplete(count)
        }
    }

    fun markSelectedConversationsUnread(onComplete: (Int) -> Unit = {}) {
        val targetIds = selectedThreadIds.toSet()
        if (targetIds.isEmpty()) return

        viewModelScope.launch {
            val count = targetIds.size
            val addressById = _uiState.value.threads
                .filter { it.threadId in targetIds }
                .associate { it.threadId to it.address }
            val updatedThreads = _uiState.value.threads.map {
                if (it.threadId in targetIds) {
                    it.copy(isMarkedUnread = true)
                } else {
                    it
                }
            }
            val hasChanges = updatedThreads != _uiState.value.threads
            _uiState.value = _uiState.value.copy(
                threads = updatedThreads,
                filteredThreads = _uiState.value.filteredThreads.map {
                    if (it.threadId in targetIds) {
                        it.copy(isMarkedUnread = true)
                    } else {
                        it
                    }
                }
            )
            for (threadId in targetIds) {
                repository.markThreadUnread(threadId, addressById[threadId].orEmpty())
            }
            if (hasChanges) {
                repository.saveCachedThreads(updatedThreads)
            }
            clearSelection()
            loadThreads(silent = true, force = true)
            onComplete(count)
        }
    }

    fun markAllConversationsRead(onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val updatedThreads = _uiState.value.threads.map {
                it.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
            }
            _uiState.value = _uiState.value.copy(
                threads = updatedThreads,
                filteredThreads = _uiState.value.filteredThreads.map {
                    it.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
                }
            )
            repository.markAllMessagesRead()
            loadThreads(silent = true, force = true)
            onComplete()
        }
    }

    fun toggleThreadRead(thread: ConversationThread, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val wasUnread = thread.unreadCount > 0 || thread.isUnreadSpam || thread.isMarkedUnread
            val updatedThreads = _uiState.value.threads.map {
                if (it.threadId == thread.threadId) {
                    if (wasUnread) {
                        it.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
                    } else {
                        it.copy(isMarkedUnread = true)
                    }
                } else {
                    it
                }
            }
            val hasChanges = updatedThreads != _uiState.value.threads
            _uiState.value = _uiState.value.copy(
                threads = updatedThreads,
                filteredThreads = _uiState.value.filteredThreads.map {
                    if (it.threadId == thread.threadId) {
                        if (wasUnread) {
                            it.copy(unreadCount = 0, isUnreadSpam = false, isMarkedUnread = false)
                        } else {
                            it.copy(isMarkedUnread = true)
                        }
                    } else {
                        it
                    }
                }
            )
            if (wasUnread) {
                repository.markThreadRead(thread.threadId, thread.address)
            } else {
                repository.markThreadUnread(thread.threadId, thread.address)
            }
            if (hasChanges) {
                repository.saveCachedThreads(updatedThreads)
            }
            loadThreads(silent = true, force = true)
            onComplete(!wasUnread)
        }
    }

    fun deleteSingleConversation(thread: ConversationThread, onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val success = repository.deleteThread(thread.threadId)
            if (success) {
                val updatedThreads = _uiState.value.threads.filter { it.threadId != thread.threadId }
                val updatedFiltered = _uiState.value.filteredThreads.filter { it.threadId != thread.threadId }
                rawMatchingMessages = rawMatchingMessages.filter { it.threadId != thread.threadId }
                val updatedMessages = _uiState.value.matchingMessages.filter { it.threadId != thread.threadId }
                _uiState.value = _uiState.value.copy(
                    threads = updatedThreads,
                    filteredThreads = updatedFiltered,
                    matchingMessages = updatedMessages
                )
                repository.saveCachedThreads(updatedThreads)
                onComplete()
            }
        }
    }

    fun loadTabs() {
        viewModelScope.launch {
            val tabs = repository.getAllTabs()
            val current = _uiState.value
            val validSelectedTabId = if (current.selectedTabId != null && tabs.any { it.id == current.selectedTabId }) {
                current.selectedTabId
            } else {
                null
            }
            val nextState = current.copy(tabs = tabs, selectedTabId = validSelectedTabId)
            _uiState.value = nextState.copy(
                filteredThreads = filterThreads(current.threads, current.searchQuery.trim(), validSelectedTabId, tabs),
                matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
            )
        }
    }

    fun selectTab(tabId: Long?) {
        val current = _uiState.value
        if (current.selectedTabId == tabId) return
        val nextState = current.copy(selectedTabId = tabId)
        _uiState.value = nextState.copy(
            filteredThreads = filterThreads(current.threads, current.searchQuery.trim(), tabId, current.tabs),
            matchingMessages = filterMatchingMessages(rawMatchingMessages, nextState)
        )
    }

    fun createTab(name: String, addresses: Collection<String> = emptyList(), onCreated: (Long) -> Unit = {}) {
        viewModelScope.launch {
            val id = repository.createTab(name, addresses)
            if (id != -1L) {
                selectTab(id)
                onCreated(id)
            }
        }
    }

    fun renameTab(tabId: Long, newName: String) {
        viewModelScope.launch {
            repository.updateTabName(tabId, newName)
        }
    }

    fun reorderTabs(reorderedTabs: List<SenderTab>) {
        val current = _uiState.value
        _uiState.value = current.copy(tabs = reorderedTabs)
        viewModelScope.launch {
            repository.updateTabOrder(reorderedTabs.map { it.id })
        }
    }

    fun deleteTab(tabId: Long) {
        viewModelScope.launch {
            if (_uiState.value.selectedTabId == tabId) {
                selectTab(null)
            }
            repository.deleteTab(tabId)
        }
    }

    fun addSelectedToTab(tabId: Long, onComplete: (Int) -> Unit = {}) {
        val targetIds = selectedThreadIds.toSet()
        if (targetIds.isEmpty()) return
        val addresses = _uiState.value.threads
            .filter { it.threadId in targetIds }
            .map { it.address }
        viewModelScope.launch {
            repository.addSendersToTab(tabId, addresses)
            clearSelection()
            onComplete(addresses.size)
        }
    }

    fun addSelectedToTabs(tabIds: Collection<Long>, onComplete: (Int) -> Unit = {}) {
        val targetIds = selectedThreadIds.toSet()
        if (targetIds.isEmpty()) return
        val addresses = _uiState.value.threads
            .filter { it.threadId in targetIds }
            .map { it.address }
        viewModelScope.launch {
            for (tabId in tabIds) {
                repository.addSendersToTab(tabId, addresses)
            }
            clearSelection()
            onComplete(addresses.size)
        }
    }

    fun createTabWithSelected(name: String, onCreated: (Long) -> Unit = {}) {
        val targetIds = selectedThreadIds.toSet()
        val addresses = _uiState.value.threads
            .filter { it.threadId in targetIds }
            .map { it.address }
        viewModelScope.launch {
            val id = repository.createTab(name, addresses)
            clearSelection()
            if (id != -1L) {
                selectTab(id)
                onCreated(id)
            }
        }
    }

    fun setTabSenders(tabId: Long, addresses: Collection<String>) {
        viewModelScope.launch {
            repository.setTabSenders(tabId, addresses)
        }
    }

    fun hasPhoneStatePermission(): Boolean = repository.simRepository.hasPhoneStatePermission()

    fun isMultiSimSupported(): Boolean = repository.simRepository.isMultiSimSupported()

    fun refreshSims() {
        repository.simRepository.refreshSims()
    }
}

private const val SMS_OBSERVER_DEBOUNCE_MS = 400L
private const val DRAFTS_REFRESH_DEBOUNCE_MS = 250L
private const val SILENT_LOAD_MIN_INTERVAL_MS = 3_000L
private const val SEARCH_DEBOUNCE_MS = 180L
private const val SEARCH_MIN_QUERY_LENGTH = 2
private const val SMS_PERMISSION_ERROR = "SMS permission required"
