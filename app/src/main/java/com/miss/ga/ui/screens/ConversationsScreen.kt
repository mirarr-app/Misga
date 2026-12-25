package com.miss.ga.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MarkChatRead
import androidx.compose.material.icons.filled.MarkChatUnread
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miss.ga.ChatNav
import com.miss.ga.R
import com.miss.ga.data.model.ConversationThread
import com.miss.ga.data.model.SearchFilter
import com.miss.ga.data.model.SearchMessageResult
import com.miss.ga.data.util.SearchTextUtils
import androidx.compose.ui.semantics.Role
import com.miss.ga.data.model.SenderTab
import com.miss.ga.theme.PillShape
import com.miss.ga.ui.components.AddToTabDialog
import com.miss.ga.ui.components.ContactProfileDialog
import com.miss.ga.ui.components.ConversationAvatar
import com.miss.ga.ui.components.CreateTabDialog
import com.miss.ga.ui.components.CustomizationSheet
import com.miss.ga.ui.components.DefaultSmsBanner
import com.miss.ga.ui.components.DeleteTabDialog
import com.miss.ga.ui.components.GeneralSearchBar
import com.miss.ga.ui.components.ManageTabSendersDialog
import com.miss.ga.ui.components.RenameTabDialog
import com.miss.ga.ui.components.SearchFilterChipsRow
import com.miss.ga.ui.components.SearchScopeBanner
import com.miss.ga.ui.components.SearchSuggestionsPanel
import com.miss.ga.ui.components.SenderTabRow
import com.miss.ga.ui.components.SimBadge
import com.miss.ga.ui.components.SimFilterRow
import com.miss.ga.ui.components.TabOptionsMenuSheet
import com.miss.ga.ui.util.SmsDateFormats
import com.miss.ga.ui.util.applicationViewModel
import com.miss.ga.ui.util.senderDisplayName
import com.miss.ga.ui.util.contentAware
import com.miss.ga.ui.viewmodel.ConversationsViewModel
import com.miss.ga.util.DefaultSmsAppHelper

private val ListBottomFabPadding = 88.dp
private val AvatarDividerInset = 78.dp
private val NoSelectionIds: Set<Long> = emptySet()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationsScreen(
    onNavigateToChat: (ChatNav) -> Unit,
    onNavigateToFilterStudio: () -> Unit,
    onNavigateToCompose: () -> Unit,
    onNavigateToTestLab: () -> Unit = {},
    onNavigateToBlockedSenders: () -> Unit = {},
    viewModel: ConversationsViewModel = applicationViewModel(),
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val selectedThreadIds = viewModel.selectedThreadIds
    val isSelectionMode = viewModel.isSelectionMode
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current

    val defaultSmsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshDefaultSmsStatus()
        viewModel.loadThreads(force = true)
    }

    val phoneStatePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            viewModel.setShowSimFilterEnabled(true)
            viewModel.refreshSims()
        } else {
            Toast.makeText(context, R.string.phone_state_permission_needed_sim, Toast.LENGTH_SHORT).show()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onInboxResumed()
    }

    val openChat: (ChatNav) -> Unit = { nav ->
        viewModel.clearUnreadForThread(nav.threadId, nav.address)
        onNavigateToChat(nav)
    }

    val simSlotMap = remember(state.availableSims) {
        state.availableSims.associate { it.subscriptionId to it.slotNumber }
    }
    val hasMultipleSims = state.availableSims.size > 1

    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var showCreateTabDialog by remember { mutableStateOf(false) }
    var tabToRename by remember { mutableStateOf<SenderTab?>(null) }
    var tabToDelete by remember { mutableStateOf<SenderTab?>(null) }
    var tabToManageSenders by remember { mutableStateOf<SenderTab?>(null) }
    var tabForOptionsMenu by remember { mutableStateOf<SenderTab?>(null) }
    var showAddToTabDialog by remember { mutableStateOf(false) }
    var activeProfileDialogInfo by remember { mutableStateOf<ProfileDialogData?>(null) }
    var showCustomizationSheet by remember { mutableStateOf(false) }
    var threadPendingDelete by remember { mutableStateOf<ConversationThread?>(null) }
    var expandMatchedConversations by remember(state.searchQuery, state.searchFilter) { mutableStateOf(false) }

    val isSearchModeOpen = state.isSearchFocused || state.searchQuery.isNotEmpty() || state.searchFilter != SearchFilter.ALL
    val isSearchFilteringActive = state.searchQuery.isNotBlank() || state.searchFilter != SearchFilter.ALL

    BackHandler(enabled = isSelectionMode || isSearchModeOpen) {
        if (isSelectionMode) {
            viewModel.clearSelection()
        } else {
            focusManager.clearFocus()
            viewModel.clearSearch()
        }
    }

    val currentlyVisibleThreads = remember(state.filteredThreads, state.showContactsOnly) {
        if (state.showContactsOnly) state.filteredThreads.filter { it.isContact } else state.filteredThreads
    }
    val isDebuggable = remember(context) {
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    Scaffold(
        topBar = {
            ConversationsTopBar(
                isSelectionMode = isSelectionMode,
                selectedThreadIds = selectedThreadIds,
                visibleThreads = currentlyVisibleThreads,
                showContactsOnly = state.showContactsOnly,
                threads = state.threads,
                isDebuggable = isDebuggable,
                onClearSelection = { viewModel.clearSelection() },
                onSelectAll = { viewModel.selectAllThreads() },
                onMarkSelectedRead = {
                    viewModel.markSelectedConversationsRead { count ->
                        Toast.makeText(
                            context,
                            "Marked $count conversation${if (count > 1) "s" else ""} as read",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                },
                onMarkSelectedUnread = {
                    viewModel.markSelectedConversationsUnread { count ->
                        Toast.makeText(
                            context,
                            "Marked $count conversation${if (count > 1) "s" else ""} as unread",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                },
                onDeleteSelected = { showBatchDeleteDialog = true },
                showTabs = state.showTabs,
                onAddToTab = { showAddToTabDialog = true },
                onToggleContactsOnly = {
                    viewModel.toggleContactsOnly()
                    val msg = if (!state.showContactsOnly) "Showing contacts only" else "Showing all conversations"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                },
                onMarkAllRead = {
                    val hasUnread = state.threads.any { it.unreadCount > 0 || it.isMarkedUnread }
                    if (hasUnread) {
                        viewModel.markAllConversationsRead {
                            Toast.makeText(context, "All conversations marked as read", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "All conversations are already read", Toast.LENGTH_SHORT).show()
                    }
                },
                onNavigateToTestLab = onNavigateToTestLab,
                onNavigateToFilterStudio = onNavigateToFilterStudio,
                onOpenCustomization = { showCustomizationSheet = true }
            )
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = !isSelectionMode,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                ExtendedFloatingActionButton(
                    onClick = onNavigateToCompose,
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    text = {
                        Text(
                            "New Message",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = PillShape
                )
            }
        },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AnimatedVisibility(
                visible = !isSelectionMode,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                GeneralSearchBar(
                    query = state.searchQuery,
                    isSearchActive = isSearchModeOpen,
                    isSearching = state.isSearching,
                    onQueryChange = { viewModel.onSearchQueryChanged(it) },
                    onFocusChange = { viewModel.setSearchFocused(it) },
                    onBackClick = { viewModel.clearSearch() },
                    onClearClick = { viewModel.onSearchQueryChanged("") },
                    onSubmit = { viewModel.submitSearchQuery() },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            AnimatedVisibility(
                visible = !isSelectionMode && isSearchModeOpen,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                SearchFilterChipsRow(
                    selectedFilter = state.searchFilter,
                    onSelectFilter = { filter ->
                        if (state.searchQuery.isBlank()) focusManager.clearFocus()
                        viewModel.setSearchFilter(filter)
                    }
                )
            }

            val activeTabForScope = if (state.showTabs) {
                state.selectedTabId?.let { id -> state.tabs.find { it.id == id } }
            } else null
            val activeSimForScope = if (state.showSimFilter && hasMultipleSims) {
                state.selectedSimFilterSubId?.let { subId -> state.availableSims.find { it.subscriptionId == subId } }
            } else null
            val scopeLabel = remember(activeTabForScope, activeSimForScope) {
                buildList {
                    activeTabForScope?.let { add(it.name) }
                    activeSimForScope?.let { add("SIM ${it.slotNumber}") }
                }.joinToString(" · ")
            }

            AnimatedVisibility(
                visible = !isSelectionMode && isSearchFilteringActive && scopeLabel.isNotEmpty(),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                SearchScopeBanner(
                    scopeLabel = scopeLabel,
                    onSearchAllClick = { viewModel.clearSearchScope() }
                )
            }

            AnimatedVisibility(
                visible = !isSelectionMode && !isSearchModeOpen && state.showTabs,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                SenderTabRow(
                    tabs = state.tabs,
                    selectedTabId = state.selectedTabId,
                    threads = state.threads,
                    onSelectTab = { viewModel.selectTab(it) },
                    onCreateTabClick = { showCreateTabDialog = true },
                    onTabOptionsClick = { tabForOptionsMenu = it },
                    onReorderTabs = { viewModel.reorderTabs(it) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            AnimatedVisibility(
                visible = !isSelectionMode && !isSearchModeOpen && hasMultipleSims && state.showSimFilter,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                SimFilterRow(
                    availableSims = state.availableSims,
                    selectedSubId = state.selectedSimFilterSubId,
                    threads = state.threads,
                    onSelectSubId = { viewModel.selectSimFilter(it) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (!state.hasSmsPermission) {
                Surface(
                    shape = PillShape,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.sms_permission_needed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                                context.startActivity(settingsIntent)
                            }
                        ) {
                            Text(stringResource(R.string.open_settings))
                        }
                    }
                }
            }

            val loadError = state.error
            if (loadError != null && state.hasSmsPermission) {
                Surface(
                    shape = PillShape,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = loadError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { viewModel.loadThreads(force = true) }) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
            }

            if (!state.isDefaultSmsApp) {
                DefaultSmsBanner(
                    onRequestDefault = {
                        DefaultSmsAppHelper.requestDefaultSmsApp(context) { intent ->
                            defaultSmsLauncher.launch(intent)
                        }
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            val displayedThreads = currentlyVisibleThreads
            val displayedMessages = state.matchingMessages
            val showSuggestionsPanel = state.isSearchFocused && !isSearchFilteringActive && !isSelectionMode
            val showMinCharsHint = state.searchQuery.trim().length == 1 && state.searchFilter == SearchFilter.ALL

            if (state.isLoading && state.threads.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            } else if (showSuggestionsPanel) {
                SearchSuggestionsPanel(
                    recentSearches = state.recentSearches,
                    onRecentClick = { recent ->
                        focusManager.clearFocus()
                        viewModel.submitSearchQuery(recent)
                    },
                    onRemoveRecent = { recent -> viewModel.removeRecentSearch(recent) },
                    onClearAllRecent = { viewModel.clearRecentSearches() },
                    onQuickFilterClick = { filter ->
                        focusManager.clearFocus()
                        viewModel.setSearchFilter(filter)
                    },
                    modifier = Modifier.fillMaxSize()
                )
            } else if (isSearchFilteringActive) {
                val hasResults = displayedThreads.isNotEmpty() || displayedMessages.isNotEmpty()

                if (state.isSearching && !hasResults) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                } else if (!hasResults) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.size(80.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Search,
                                        contentDescription = stringResource(R.string.search_no_results_title),
                                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                                        modifier = Modifier.size(40.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = if (state.searchQuery.isNotBlank()) {
                                    stringResource(R.string.search_no_results_query, state.searchQuery.trim())
                                } else {
                                    stringResource(R.string.search_no_results_title)
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (showMinCharsHint) {
                                    stringResource(R.string.search_min_chars_hint)
                                } else {
                                    stringResource(R.string.search_no_results_hint)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                            if (state.searchFilter != SearchFilter.ALL || scopeLabel.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(14.dp))
                                FilledTonalButton(
                                    onClick = {
                                        viewModel.setSearchFilter(SearchFilter.ALL)
                                        if (scopeLabel.isNotEmpty()) viewModel.clearSearchScope()
                                    },
                                    shape = PillShape
                                ) {
                                    Text(
                                        text = if (state.searchFilter != SearchFilter.ALL) {
                                            stringResource(R.string.search_clear_filters)
                                        } else {
                                            stringResource(R.string.search_all_action)
                                        },
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val collapsedLimit = 3
                    val shouldCollapseThreads = displayedThreads.size > collapsedLimit &&
                        displayedMessages.isNotEmpty() &&
                        !expandMatchedConversations
                    val threadsToShow = if (shouldCollapseThreads) {
                        displayedThreads.take(collapsedLimit)
                    } else {
                        displayedThreads
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(if (state.isSearching) 0.65f else 1f),
                        contentPadding = PaddingValues(bottom = ListBottomFabPadding)
                    ) {
                        if (showMinCharsHint) {
                            item(key = "min_chars_hint") {
                                Text(
                                    text = stringResource(R.string.search_min_chars_hint),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                )
                            }
                        }
                        if (displayedThreads.isNotEmpty()) {
                            item(key = "header_conversations") {
                                SearchSectionHeader(
                                    title = stringResource(R.string.search_section_conversations),
                                    countText = displayedThreads.size.toString()
                                )
                            }
                            items(
                                items = threadsToShow,
                                key = { "thread_${it.threadId}" },
                                contentType = { "thread" }
                            ) { thread ->
                                ConversationItem(
                                    thread = thread,
                                    selectedIds = NoSelectionIds,
                                    isSelectionMode = false,
                                    simSlotNumber = if (hasMultipleSims) simSlotMap[thread.subId] else null,
                                    onClick = {
                                        focusManager.clearFocus()
                                        viewModel.recordRecentSearch(state.searchQuery)
                                        openChat(
                                            ChatNav(
                                                threadId = thread.threadId,
                                                address = thread.address,
                                                contactName = thread.contactName,
                                                initialSubId = thread.subId,
                                                initialSearchQuery = state.searchQuery.trim().takeIf { it.isNotEmpty() }
                                            )
                                        )
                                    },
                                    onLongClick = {},
                                    onAvatarClick = {
                                        activeProfileDialogInfo = ProfileDialogData(
                                            threadId = thread.threadId,
                                            address = thread.address,
                                            contactName = thread.contactName,
                                            photoUri = thread.photoUri,
                                            contactLookupUri = thread.contactLookupUri,
                                            isContact = thread.isContact,
                                            subId = thread.subId
                                        )
                                    }
                                )
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = AvatarDividerInset, end = 16.dp),
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                )
                            }
                            if (displayedThreads.size > collapsedLimit && displayedMessages.isNotEmpty()) {
                                item(key = "toggle_more_conversations") {
                                    TextButton(
                                        onClick = { expandMatchedConversations = !expandMatchedConversations },
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (expandMatchedConversations) {
                                                stringResource(R.string.search_show_fewer_conversations)
                                            } else {
                                                stringResource(R.string.search_show_all_conversations, displayedThreads.size)
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }

                        if (displayedMessages.isNotEmpty()) {
                            item(key = "header_messages") {
                                SearchSectionHeader(
                                    title = stringResource(R.string.search_section_messages),
                                    countText = if (state.isSearchCapped) {
                                        "${displayedMessages.size}+"
                                    } else {
                                        displayedMessages.size.toString()
                                    }
                                )
                            }
                            items(
                                items = displayedMessages,
                                key = { "msg_${it.messageId}" },
                                contentType = { "search_msg" }
                            ) { msg ->
                                SearchMessageResultItem(
                                    item = msg,
                                    searchQuery = state.searchQuery,
                                    simSlotNumber = if (hasMultipleSims) simSlotMap[msg.subId] else null,
                                    onClick = {
                                        focusManager.clearFocus()
                                        viewModel.recordRecentSearch(state.searchQuery)
                                        openChat(
                                            ChatNav(
                                                threadId = msg.threadId,
                                                address = msg.address,
                                                contactName = msg.contactName,
                                                initialMessageId = msg.messageId,
                                                initialSubId = msg.subId,
                                                initialSearchQuery = state.searchQuery.trim().takeIf { it.isNotEmpty() }
                                            )
                                        )
                                    },
                                    onAvatarClick = {
                                        activeProfileDialogInfo = ProfileDialogData(
                                            threadId = msg.threadId,
                                            address = msg.address,
                                            contactName = msg.contactName,
                                            photoUri = msg.photoUri,
                                            contactLookupUri = msg.contactLookupUri,
                                            isContact = !msg.contactName.isNullOrBlank(),
                                            subId = msg.subId
                                        )
                                    }
                                )
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = AvatarDividerInset, end = 16.dp),
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                )
                            }
                        }
                    }
                }
            } else if (displayedThreads.isEmpty()) {
                val selectedTab = if (state.showTabs) state.selectedTabId?.let { id -> state.tabs.find { it.id == id } } else null
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.size(80.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (selectedTab != null) Icons.Default.FolderOpen
                                    else if (state.showContactsOnly) Icons.Default.Contacts
                                    else Icons.Default.Shield,
                                    contentDescription = "No messages",
                                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                                    modifier = Modifier.size(40.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = if (selectedTab != null) "No conversations in \"${selectedTab.name}\""
                            else if (state.showContactsOnly) "No contacts found"
                            else "No SMS messages found",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (selectedTab != null) {
                                if (selectedTab.senderAddresses.isEmpty()) {
                                    "No senders have been added to this tab yet"
                                } else {
                                    "None of the senders in this tab have messages in your inbox"
                                }
                            }
                            else if (state.showContactsOnly) "Conversations with saved contacts will appear here"
                            else "Incoming SMS messages will appear here",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                        if (selectedTab != null) {
                            Spacer(modifier = Modifier.height(16.dp))
                            FilledTonalButton(
                                onClick = { tabToManageSenders = selectedTab },
                                shape = PillShape
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Manage Senders", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            } else {
                val markReadToast = stringResource(R.string.swipe_mark_read)
                val markUnreadToast = stringResource(R.string.swipe_mark_unread)
                ConversationsInboxList(
                    threads = displayedThreads,
                    selectedIds = selectedThreadIds,
                    isSelectionMode = isSelectionMode,
                    simSlotMap = simSlotMap,
                    hasMultipleSims = hasMultipleSims,
                    enableSwipeGestures = state.enableSwipeGestures,
                    onOpenChat = openChat,
                    onToggleSelect = viewModel::toggleSelectThread,
                    onEnterSelection = viewModel::enterSelectionMode,
                    onAvatarClick = { thread ->
                        activeProfileDialogInfo = ProfileDialogData(
                            threadId = thread.threadId,
                            address = thread.address,
                            contactName = thread.contactName,
                            photoUri = thread.photoUri,
                            contactLookupUri = thread.contactLookupUri,
                            isContact = thread.isContact,
                            subId = thread.subId
                        )
                    },
                    onSwipeToggleRead = { thread ->
                        viewModel.toggleThreadRead(thread) { isNowUnread ->
                            val msg = if (isNowUnread) markUnreadToast else markReadToast
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onSwipeDelete = { thread ->
                        threadPendingDelete = thread
                    }
                )
            }
        }
    }

    threadPendingDelete?.let { thread ->
        val displayName = senderDisplayName(thread.contactName, thread.address)
        AlertDialog(
            onDismissRequest = { threadPendingDelete = null },
            title = {
                Text(
                    text = stringResource(R.string.delete_conversation_confirm),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Are you sure you want to delete this conversation with $displayName? All messages will be permanently removed.",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val threadToDelete = thread
                        threadPendingDelete = null
                        viewModel.deleteSingleConversation(threadToDelete) {
                            Toast.makeText(context, "Deleted conversation", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) {
                    Text(stringResource(R.string.swipe_delete), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { threadPendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showBatchDeleteDialog) {
        BatchDeleteConversationsDialog(
            selectedThreadIds = selectedThreadIds,
            onDismiss = { showBatchDeleteDialog = false },
            onConfirm = { deletedCount ->
                Toast.makeText(
                    context,
                    "Deleted $deletedCount conversation${if (deletedCount > 1) "s" else ""}",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onDelete = { onComplete -> viewModel.deleteSelectedConversations(onComplete) }
        )
    }

    if (showCreateTabDialog) {
        CreateTabDialog(
            onDismiss = { showCreateTabDialog = false },
            onCreate = { name ->
                viewModel.createTab(name) {
                    Toast.makeText(context, "Created tab \"$name\"", Toast.LENGTH_SHORT).show()
                }
                showCreateTabDialog = false
            }
        )
    }

    tabToRename?.let { tab ->
        RenameTabDialog(
            currentName = tab.name,
            onDismiss = { tabToRename = null },
            onRename = { newName ->
                viewModel.renameTab(tab.id, newName)
                Toast.makeText(context, "Renamed tab to \"$newName\"", Toast.LENGTH_SHORT).show()
                tabToRename = null
            }
        )
    }

    tabToDelete?.let { tab ->
        DeleteTabDialog(
            tabName = tab.name,
            onDismiss = { tabToDelete = null },
            onConfirm = {
                viewModel.deleteTab(tab.id)
                Toast.makeText(context, "Deleted tab \"${tab.name}\"", Toast.LENGTH_SHORT).show()
                tabToDelete = null
            }
        )
    }

    tabForOptionsMenu?.let { tab ->
        TabOptionsMenuSheet(
            tab = tab,
            onDismiss = { tabForOptionsMenu = null },
            onManageSenders = {
                tabToManageSenders = tab
                tabForOptionsMenu = null
            },
            onRename = {
                tabToRename = tab
                tabForOptionsMenu = null
            },
            onDelete = {
                tabToDelete = tab
                tabForOptionsMenu = null
            }
        )
    }

    tabToManageSenders?.let { tab ->
        ManageTabSendersDialog(
            tab = tab,
            allThreads = state.threads,
            onDismiss = { tabToManageSenders = null },
            onSave = { addresses ->
                viewModel.setTabSenders(tab.id, addresses)
                Toast.makeText(
                    context,
                    "Updated senders in \"${tab.name}\"",
                    Toast.LENGTH_SHORT
                ).show()
                tabToManageSenders = null
            }
        )
    }

    if (showAddToTabDialog) {
        AddToTabDialog(
            selectedCount = selectedThreadIds.size,
            tabs = state.tabs,
            onDismiss = { showAddToTabDialog = false },
            onAssignToTabs = { tabIds ->
                viewModel.addSelectedToTabs(tabIds) { count ->
                    Toast.makeText(
                        context,
                        "Added $count conversation${if (count > 1) "s" else ""} to tab",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                showAddToTabDialog = false
            },
            onCreateNewTab = {
                showAddToTabDialog = false
                showCreateTabDialog = true
            }
        )
    }

    activeProfileDialogInfo?.let { profile ->
        ContactProfileDialog(
            address = profile.address,
            contactName = profile.contactName,
            photoUri = profile.photoUri,
            contactLookupUri = profile.contactLookupUri,
            isContact = profile.isContact,
            onDismiss = { activeProfileDialogInfo = null },
            onOpenInfo = {
                activeProfileDialogInfo = null
                openChat(
                    ChatNav(
                        threadId = profile.threadId,
                        address = profile.address,
                        contactName = profile.contactName,
                        initialSubId = profile.subId
                    )
                )
            }
        )
    }

    if (showCustomizationSheet) {
        CustomizationSheet(
            showTabs = state.showTabs,
            onToggleShowTabs = { enabled ->
                viewModel.setShowTabsEnabled(enabled)
            },
            showSimFilter = state.showSimFilter,
            hasPhoneStatePermission = viewModel.hasPhoneStatePermission(),
            onToggleShowSimFilter = { enabled ->
                if (enabled && !viewModel.hasPhoneStatePermission()) {
                    phoneStatePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                } else {
                    viewModel.setShowSimFilterEnabled(enabled)
                }
            },
            noSpamForContacts = state.noSpamForContacts,
            onToggleNoSpamForContacts = { enabled ->
                viewModel.setNoSpamForContactsEnabled(enabled)
            },
            enableDateTapShamsiToggle = state.enableDateTapShamsiToggle,
            onToggleDateTapShamsi = { enabled ->
                viewModel.setDateTapShamsiEnabled(enabled)
            },
            showNotificationDeleteAction = state.showNotificationDeleteAction,
            onToggleNotificationDeleteAction = { enabled ->
                viewModel.setNotificationDeleteActionEnabled(enabled)
            },
            enableSwipeGestures = state.enableSwipeGestures,
            onToggleSwipeGestures = { enabled ->
                viewModel.setSwipeGesturesEnabled(enabled)
            },
            undoSendEnabled = state.undoSendEnabled,
            onToggleUndoSend = { enabled ->
                viewModel.setUndoSendEnabled(enabled)
            },
            undoSendDelaySeconds = state.undoSendDelaySeconds,
            onChangeUndoSendDelay = { seconds ->
                viewModel.setUndoSendDelaySeconds(seconds)
            },
            onNavigateToBlockedSenders = {
                showCustomizationSheet = false
                onNavigateToBlockedSenders()
            },
            blockedMutedCount = state.blockedMutedCount,
            onDismiss = { showCustomizationSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationsTopBar(
    isSelectionMode: Boolean,
    selectedThreadIds: Set<Long>,
    visibleThreads: List<ConversationThread>,
    showContactsOnly: Boolean,
    threads: List<ConversationThread>,
    isDebuggable: Boolean,
    onClearSelection: () -> Unit,
    onSelectAll: () -> Unit,
    onMarkSelectedRead: () -> Unit,
    onMarkSelectedUnread: () -> Unit,
    onDeleteSelected: () -> Unit,
    showTabs: Boolean = true,
    onAddToTab: () -> Unit = {},
    onToggleContactsOnly: () -> Unit,
    onMarkAllRead: () -> Unit,
    onNavigateToTestLab: () -> Unit,
    onNavigateToFilterStudio: () -> Unit,
    onOpenCustomization: () -> Unit
) {
    if (isSelectionMode) {
        val selectedCount = selectedThreadIds.size
        val allFilteredSelected = visibleThreads.isNotEmpty() &&
                selectedThreadIds.containsAll(visibleThreads.map { it.threadId })
        TopAppBar(
            title = {
                Text(
                    text = "$selectedCount selected",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            navigationIcon = {
                IconButton(onClick = onClearSelection) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel selection",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            actions = {
                IconButton(onClick = onSelectAll) {
                    Icon(
                        imageVector = if (allFilteredSelected) Icons.Default.Deselect else Icons.Default.SelectAll,
                        contentDescription = if (allFilteredSelected) "Deselect all" else "Select all",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                if (showTabs) {
                    IconButton(onClick = onAddToTab) {
                        Icon(
                            imageVector = Icons.Default.DriveFileMove,
                            contentDescription = "Add to Tab",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                IconButton(onClick = onMarkSelectedRead) {
                    Icon(
                        imageVector = Icons.Default.MarkChatRead,
                        contentDescription = "Mark as read",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                IconButton(onClick = onMarkSelectedUnread) {
                    Icon(
                        imageVector = Icons.Default.MarkChatUnread,
                        contentDescription = "Mark as unread",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                IconButton(onClick = onDeleteSelected) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Delete selected",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            },
            windowInsets = TopAppBarDefaults.windowInsets,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        )
    } else {
        TopAppBar(
            title = {
                Column {
                    Text(
                        text = "Misga",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.5).sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = stringResource(R.string.sms_inbox),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            },
            actions = {
                val contactsButtonBg by animateColorAsState(
                    targetValue = if (showContactsOnly) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                    animationSpec = spring(),
                    label = "contactsToggleBg"
                )
                val contactsIconTint by animateColorAsState(
                    targetValue = if (showContactsOnly) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                    animationSpec = spring(),
                    label = "contactsToggleTint"
                )

                Surface(
                    shape = CircleShape,
                    color = contactsButtonBg,
                    modifier = Modifier.padding(end = 6.dp)
                ) {
                    IconButton(onClick = onToggleContactsOnly) {
                        Icon(
                            imageVector = Icons.Default.Contacts,
                            contentDescription = if (showContactsOnly) "Showing contacts only (Tap to show all)" else "Filter by contacts only",
                            tint = contactsIconTint
                        )
                    }
                }

                if (threads.isNotEmpty()) {
                    val hasUnread = threads.any { it.unreadCount > 0 || it.isMarkedUnread }
                    Surface(
                        shape = CircleShape,
                        color = if (hasUnread) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        IconButton(onClick = onMarkAllRead) {
                            Icon(
                                imageVector = Icons.Default.MarkChatRead,
                                contentDescription = "Mark all as read",
                                tint = if (hasUnread) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                if (isDebuggable) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        IconButton(onClick = onNavigateToTestLab) {
                            Icon(
                                imageVector = Icons.Default.BugReport,
                                contentDescription = "Test Lab & Simulator",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.padding(end = 6.dp)
                ) {
                    IconButton(onClick = onNavigateToFilterStudio) {
                        Icon(
                            imageVector = Icons.Default.FilterAlt,
                            contentDescription = "Filter Studio",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.padding(end = 8.dp)
                ) {
                    IconButton(onClick = onOpenCustomization) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "Customize",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            },
            windowInsets = TopAppBarDefaults.windowInsets,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        )
    }
}

@Composable
private fun ConversationsInboxList(
    threads: List<ConversationThread>,
    selectedIds: Set<Long>,
    isSelectionMode: Boolean,
    simSlotMap: Map<Int, Int> = emptyMap(),
    hasMultipleSims: Boolean = false,
    enableSwipeGestures: Boolean = true,
    onOpenChat: (ChatNav) -> Unit,
    onToggleSelect: (Long) -> Unit,
    onEnterSelection: (Long) -> Unit,
    onAvatarClick: (ConversationThread) -> Unit,
    onSwipeToggleRead: (ConversationThread) -> Unit = {},
    onSwipeDelete: (ConversationThread) -> Unit = {}
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = ListBottomFabPadding)
    ) {
        items(
            items = threads,
            key = { it.threadId },
            contentType = { "thread" }
        ) { thread ->
            SwipeableConversationItem(
                thread = thread,
                selectedIds = selectedIds,
                isSelectionMode = isSelectionMode,
                simSlotNumber = if (hasMultipleSims) simSlotMap[thread.subId] else null,
                enableSwipeGestures = enableSwipeGestures,
                onClick = {
                    if (isSelectionMode) {
                        onToggleSelect(thread.threadId)
                    } else {
                        onOpenChat(
                            ChatNav(
                                threadId = thread.threadId,
                                address = thread.address,
                                contactName = thread.contactName,
                                initialSubId = thread.subId
                            )
                        )
                    }
                },
                onLongClick = {
                    if (isSelectionMode) {
                        onToggleSelect(thread.threadId)
                    } else {
                        onEnterSelection(thread.threadId)
                    }
                },
                onAvatarClick = {
                    onAvatarClick(thread)
                },
                onSwipeToggleRead = onSwipeToggleRead,
                onSwipeDelete = onSwipeDelete
            )
            HorizontalDivider(
                modifier = Modifier.padding(start = AvatarDividerInset, end = 16.dp),
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
            )
        }
    }
}

internal object SwipeActionDefaults {
    /**
     * Required fraction of row width to commit a swipe action.
     * Prevents accidental triggers from minor horizontal drift during normal vertical scrolls or taps.
     */
    const val THRESHOLD_FRACTION = 0.4f

    /**
     * Fallback minimum horizontal travel distance in dp when item width is not yet measured.
     */
    val FallbackThresholdDp = 140.dp

    fun positionalThreshold(totalDistance: Float): Float {
        return totalDistance * THRESHOLD_FRACTION
    }

    fun isDismissAllowed(
        target: SwipeToDismissBoxValue,
        offsetPx: Float,
        totalWidthPx: Float,
        fallbackThresholdPx: Float
    ): Boolean {
        if (target == SwipeToDismissBoxValue.Settled) return true
        if (offsetPx.isNaN()) return false
        val threshold = if (totalWidthPx > 0f) {
            totalWidthPx * THRESHOLD_FRACTION
        } else {
            fallbackThresholdPx
        }
        return when (target) {
            SwipeToDismissBoxValue.StartToEnd -> offsetPx >= threshold
            SwipeToDismissBoxValue.EndToStart -> offsetPx <= -threshold
            SwipeToDismissBoxValue.Settled -> true
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableConversationItem(
    thread: ConversationThread,
    selectedIds: Set<Long>,
    isSelectionMode: Boolean,
    simSlotNumber: Int?,
    enableSwipeGestures: Boolean = true,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onAvatarClick: () -> Unit,
    onSwipeToggleRead: (ConversationThread) -> Unit,
    onSwipeDelete: (ConversationThread) -> Unit
) {
    if (isSelectionMode || !enableSwipeGestures) {
        ConversationItem(
            thread = thread,
            selectedIds = selectedIds,
            isSelectionMode = isSelectionMode,
            simSlotNumber = simSlotNumber,
            onClick = onClick,
            onLongClick = onLongClick,
            onAvatarClick = onAvatarClick
        )
    } else {
        val haptic = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val currentThread by rememberUpdatedState(thread)
        val currentDensity by rememberUpdatedState(LocalDensity.current)
        var itemWidthPx by remember { mutableFloatStateOf(0f) }
        val dismissStateRef = remember { arrayOfNulls<SwipeToDismissBoxState>(1) }

        @Suppress("DEPRECATION")
        val dismissState = rememberSwipeToDismissBoxState(
            confirmValueChange = { target ->
                val state = dismissStateRef[0]
                val offset = try {
                    state?.requireOffset() ?: 0f
                } catch (_: Exception) {
                    0f
                }
                SwipeActionDefaults.isDismissAllowed(
                    target = target,
                    offsetPx = offset,
                    totalWidthPx = itemWidthPx,
                    fallbackThresholdPx = with(currentDensity) { SwipeActionDefaults.FallbackThresholdDp.toPx() }
                )
            },
            positionalThreshold = { totalDistance ->
                if (totalDistance > 0f) {
                    itemWidthPx = totalDistance
                }
                SwipeActionDefaults.positionalThreshold(totalDistance)
            }
        )
        dismissStateRef[0] = dismissState

        LaunchedEffect(dismissState) {
            snapshotFlow {
                val state = dismissStateRef[0]
                val offset = try {
                    state?.requireOffset() ?: 0f
                } catch (_: Exception) {
                    0f
                }
                val dir = dismissState.dismissDirection
                dir != SwipeToDismissBoxValue.Settled && SwipeActionDefaults.isDismissAllowed(
                    target = dir,
                    offsetPx = offset,
                    totalWidthPx = itemWidthPx,
                    fallbackThresholdPx = with(currentDensity) { SwipeActionDefaults.FallbackThresholdDp.toPx() }
                )
            }
                .drop(1)
                .distinctUntilChanged()
                .collect { isThresholdReached ->
                    if (isThresholdReached) {
                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                    }
                }
        }

        SwipeToDismissBox(
            state = dismissState,
            enableDismissFromStartToEnd = true,
            enableDismissFromEndToStart = true,
            modifier = Modifier.onSizeChanged { size ->
                if (size.width > 0) {
                    itemWidthPx = size.width.toFloat()
                }
            },
            onDismiss = { direction ->
                when (direction) {
                    SwipeToDismissBoxValue.StartToEnd -> onSwipeToggleRead(currentThread)
                    SwipeToDismissBoxValue.EndToStart -> onSwipeDelete(currentThread)
                    SwipeToDismissBoxValue.Settled -> Unit
                }
                scope.launch { dismissState.reset() }
            },
            backgroundContent = {
                SwipeDismissBackground(
                    dismissState = dismissState,
                    isUnread = thread.unreadCount > 0 || thread.isUnreadSpam || thread.isMarkedUnread
                )
            }
        ) {
            ConversationItem(
                thread = thread,
                selectedIds = selectedIds,
                isSelectionMode = false,
                simSlotNumber = simSlotNumber,
                onClick = onClick,
                onLongClick = onLongClick,
                onAvatarClick = onAvatarClick
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeDismissBackground(
    dismissState: SwipeToDismissBoxState,
    isUnread: Boolean
) {
    val direction = dismissState.dismissDirection
    val isStartToEnd = direction == SwipeToDismissBoxValue.StartToEnd
    val isEndToStart = direction == SwipeToDismissBoxValue.EndToStart

    val color by animateColorAsState(
        targetValue = when {
            isStartToEnd -> MaterialTheme.colorScheme.primaryContainer
            isEndToStart -> MaterialTheme.colorScheme.errorContainer
            else -> Color.Transparent
        },
        label = "SwipeDismissBgColor"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(color)
            .padding(horizontal = 24.dp),
        contentAlignment = if (isStartToEnd) Alignment.CenterStart else Alignment.CenterEnd
    ) {
        if (isStartToEnd) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isUnread) Icons.Default.MarkChatRead else Icons.Default.MarkChatUnread,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(if (isUnread) R.string.swipe_mark_read else R.string.swipe_mark_unread),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.Bold
                )
            }
        } else if (isEndToStart) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.swipe_delete),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
private fun BatchDeleteConversationsDialog(
    selectedThreadIds: Set<Long>,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
    onDelete: ((Int) -> Unit) -> Unit
) {
    val count = selectedThreadIds.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Delete $count conversation${if (count > 1) "s" else ""}?",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Text(
                text = "Are you sure you want to delete $count selected conversation${if (count > 1) "s" else ""} and all associated messages? This action cannot be undone.",
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onDelete { deletedCount -> onConfirm(deletedCount) }
                }
            ) {
                Text("Delete", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationItem(
    thread: ConversationThread,
    selectedIds: Set<Long>,
    isSelectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    simSlotNumber: Int? = null,
    onAvatarClick: (() -> Unit)? = null
) {
    val isSelected by remember(thread.threadId) {
        derivedStateOf { thread.threadId in selectedIds }
    }
    val displayName = senderDisplayName(thread.contactName, thread.address)

    val itemBgColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
    } else {
        Color.Transparent
    }
    val dateText = remember(thread.date) { SmsDateFormats.conversationList(thread.date) }
    val isLastReceivedSpam = thread.isLastReceivedSpam

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isLastReceivedSpam) 0.46f else 1f)
            .background(itemBgColor)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(50.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isSelectionMode && isSelected) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(26.dp)
                    )
                }
            } else if (isSelectionMode) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .border(
                            width = 2.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = CircleShape
                        )
                ) {
                    ConversationAvatar(
                        address = thread.address,
                        contactName = thread.contactName,
                        photoUri = thread.photoUri,
                        size = 48.dp
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .then(
                            if (onAvatarClick != null) {
                                Modifier.clickable(
                                    role = Role.Button,
                                    onClick = onAvatarClick
                                )
                            } else Modifier
                        )
                ) {
                    ConversationAvatar(
                        address = thread.address,
                        contactName = thread.contactName,
                        photoUri = thread.photoUri,
                        size = 48.dp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            val isUnread = thread.isUnread
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleMedium.contentAware(),
                        fontWeight = if (isUnread) FontWeight.ExtraBold else FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (thread.isMuted) {
                        Spacer(modifier = Modifier.width(5.dp))
                        Icon(
                            imageVector = Icons.Default.NotificationsOff,
                            contentDescription = "Muted",
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (simSlotNumber != null) {
                        SimBadge(slotNumber = simSlotNumber)
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isUnread) FontWeight.Bold else FontWeight.Normal,
                        color = if (isUnread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                    )
                }
            }

            Spacer(modifier = Modifier.height(3.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (!thread.draft.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.draft_prefix),
                            style = MaterialTheme.typography.bodyMedium.contentAware(),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = thread.draft,
                            style = MaterialTheme.typography.bodyMedium.contentAware(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Text(
                        text = thread.snippet,
                        style = MaterialTheme.typography.bodyMedium.contentAware(),
                        color = if (isUnread) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (isUnread) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }

                if ((thread.unreadCount > 0 || thread.isMarkedUnread) && !isSelectionMode) {
                    Spacer(modifier = Modifier.width(8.dp))
                    if (thread.isUnreadSpam) {
                        Surface(
                            shape = PillShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        ) {
                            Text(
                                text = "Spam",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                fontSize = 10.sp
                            )
                        }
                    } else if (thread.unreadCount > 0) {
                        Badge(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ) {
                            Text(
                                text = thread.unreadCount.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSectionHeader(
    title: String,
    countText: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.5.sp,
            color = MaterialTheme.colorScheme.primary
        )
        Surface(
            shape = PillShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
        ) {
            Text(
                text = countText,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun SearchMessageResultItem(
    item: SearchMessageResult,
    searchQuery: String,
    onClick: () -> Unit,
    simSlotNumber: Int? = null,
    onAvatarClick: (() -> Unit)? = null
) {
    val displayName = senderDisplayName(item.contactName, item.address)
    val youPrefix = stringResource(R.string.search_you_prefix)
    val primaryColor = MaterialTheme.colorScheme.primary
    val snippetWindow = remember(item.body, searchQuery) {
        SearchTextUtils.extractSnippetWindow(item.body, searchQuery, maxChars = 120, leadingContext = 36)
    }
    val annotatedSnippet = remember(snippetWindow, searchQuery, primaryColor) {
        SearchTextUtils.buildHighlightedText(
            text = snippetWindow,
            query = searchQuery,
            highlightColor = primaryColor,
            highlightBackground = primaryColor.copy(alpha = 0.18f)
        )
    }
    val dateText = remember(item.date) { SmsDateFormats.conversationList(item.date) }
    val isUnread = item.isUnread

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (item.isSpam) 0.72f else 1f)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .then(
                    if (onAvatarClick != null) {
                        Modifier.clickable(role = Role.Button, onClick = onAvatarClick)
                    } else Modifier
                )
        ) {
            ConversationAvatar(
                address = item.address,
                contactName = item.contactName,
                photoUri = item.photoUri,
                size = 48.dp
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleMedium.contentAware(),
                    fontWeight = if (isUnread) FontWeight.ExtraBold else FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (simSlotNumber != null) {
                        SimBadge(slotNumber = simSlotNumber)
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isUnread) FontWeight.Bold else FontWeight.Normal,
                        color = if (isUnread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.Top
                ) {
                    if (item.isSent) {
                        Text(
                            text = youPrefix,
                            style = MaterialTheme.typography.bodyMedium.contentAware(),
                            color = MaterialTheme.colorScheme.outline,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = annotatedSnippet,
                        style = MaterialTheme.typography.bodyMedium.contentAware(),
                        color = if (isUnread) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (item.isSpam) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        shape = PillShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    ) {
                        Text(
                            text = stringResource(R.string.search_filter_spam),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            fontSize = 10.sp
                        )
                    }
                } else if (isUnread) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }
}

private data class ProfileDialogData(
    val threadId: Long,
    val address: String,
    val contactName: String?,
    val photoUri: String? = null,
    val contactLookupUri: String? = null,
    val isContact: Boolean = !contactName.isNullOrBlank(),
    val subId: Int = android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID
)
