package com.miss.ga.data.repository

import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import com.miss.ga.data.db.MisgaDatabaseHelper
import com.miss.ga.data.db.SpamMetaWrite
import com.miss.ga.data.model.ConversationThread
import com.miss.ga.data.model.FilterAction
import com.miss.ga.data.model.PreferredSimMode
import com.miss.ga.data.model.SearchFilter
import com.miss.ga.data.model.SearchMessageResult
import com.miss.ga.data.model.SenderPreference
import com.miss.ga.data.model.SenderTab
import com.miss.ga.data.model.SmsMessage
import com.miss.ga.data.model.ThreadSearchMatch
import com.miss.ga.data.telephony.SimRepository
import com.miss.ga.data.util.AppPreferences
import com.miss.ga.data.util.PhoneNumberKeys
import com.miss.ga.data.util.SearchTextUtils
import com.miss.ga.data.util.UserPreferences
import com.miss.ga.engine.FilterRulesCache
import com.miss.ga.engine.IncomingSmsPolicy
import com.miss.ga.engine.NotificationHelper
import com.miss.ga.engine.OtpExtractor
import com.miss.ga.engine.PreparedFilterRules
import com.miss.ga.engine.SmsFilterEngine
import com.miss.ga.receiver.SmsSendTracker
import com.miss.ga.receiver.SmsSentReceiver
import com.miss.ga.ui.util.LinkUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "SmsRepository"

class SmsRepository(
    private val context: Context,
    private val userPreferences: UserPreferences = AppPreferences(context)
) {

    private val dbHelper = MisgaDatabaseHelper.getInstance(context)

    fun isDefaultSmsApp(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null &&
                roleManager.isRoleAvailable(RoleManager.ROLE_SMS) &&
                roleManager.isRoleHeld(RoleManager.ROLE_SMS)
            ) {
                return true
            }
        }
        return try {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        } catch (_: Exception) {
            false
        }
    }

    val simRepository = SimRepository(context)

    fun putDefaultSmsSubscription(values: ContentValues, subscriptionId: Int? = null) {
        val subId = if (subscriptionId != null && subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            subscriptionId
        } else {
            defaultSmsSubscriptionId()
        }
        if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            values.put(Telephony.Sms.SUBSCRIPTION_ID, subId)
        }
    }

    private fun defaultSmsSubscriptionId(): Int = simRepository.getDefaultSmsSubscriptionId()

    private fun smsManager(subscriptionId: Int? = null): SmsManager {
        val defaultManager = context.getSystemService(SmsManager::class.java)
            ?: SmsManager.getDefault()
        val subId = if (subscriptionId != null && subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            subscriptionId
        } else {
            defaultSmsSubscriptionId()
        }
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            return defaultManager
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            defaultManager.createForSubscriptionId(subId)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getSmsManagerForSubscriptionId(subId)
        }
    }

    suspend fun getCachedThreads(): List<ConversationThread> =
        dbHelper.getCachedThreads().filterNot { thread ->
            IncomingSmsPolicy.isGhostConversation(thread.address, thread.snippet)
        }

    suspend fun saveCachedThreads(threads: List<ConversationThread>) =
        dbHelper.replaceCachedThreads(threads)

    suspend fun getThreads(): List<ConversationThread> = withContext(Dispatchers.IO) {
        val threads = mutableListOf<ConversationThread>()
        val contentResolver = context.contentResolver

        val uri = Telephony.Threads.CONTENT_URI.buildUpon()
            .appendQueryParameter("simple", "true")
            .build()

        val projection = arrayOf(
            Telephony.Threads._ID,
            Telephony.Threads.DATE,
            Telephony.Threads.MESSAGE_COUNT,
            Telephony.Threads.RECIPIENT_IDS,
            Telephony.Threads.SNIPPET,
            Telephony.Threads.READ
        )

        try {
            val threadRows = mutableListOf<ThreadProviderRow>()
            val threadIds = mutableSetOf<Long>()
            var threadsCursorOk = false

            val cursor = contentResolver.query(
                uri,
                projection,
                null, null,
                "${Telephony.Threads.DATE} DESC"
            )
            cursor?.use {
                threadsCursorOk = true
                val idIdx = it.getColumnIndexOrThrow(Telephony.Threads._ID)
                val dateIdx = it.getColumnIndexOrThrow(Telephony.Threads.DATE)
                val msgCountIdx = it.getColumnIndexOrThrow(Telephony.Threads.MESSAGE_COUNT)
                val recipientIdsIdx = it.getColumnIndexOrThrow(Telephony.Threads.RECIPIENT_IDS)
                val snippetIdx = it.getColumnIndexOrThrow(Telephony.Threads.SNIPPET)
                val readIdx = it.getColumnIndexOrThrow(Telephony.Threads.READ)

                while (it.moveToNext()) {
                    val threadId = it.getLong(idIdx)
                    threadIds.add(threadId)
                    threadRows.add(
                        ThreadProviderRow(
                            threadId = threadId,
                            date = it.getLong(dateIdx),
                            messageCount = it.getInt(msgCountIdx),
                            recipientIds = it.getString(recipientIdsIdx) ?: "",
                            snippet = it.getString(snippetIdx) ?: "",
                            read = it.getInt(readIdx) == 1
                        )
                    )
                }
            }

            val canonicalAddresses = loadCanonicalAddressMap()
            val contactDetails = loadContactDetailMap()
            val contactNames = contactDetails.mapValues { it.value.name }

            // Batch query all unread messages in a single fast query
            val unreadCounts = mutableMapOf<Long, Int>()
            val latestUnreadMessage = mutableMapOf<Long, Pair<Long, String>>() // threadId -> (msgId, body)
            try {
                val unreadCursor = contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.BODY),
                    "${Telephony.Sms.READ} = 0",
                    null,
                    "${Telephony.Sms.DATE} DESC"
                )
                unreadCursor?.use { uCursor ->
                    val idIdx = uCursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                    val tIdIdx = uCursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                    val bodyIdx = uCursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                    while (uCursor.moveToNext()) {
                        val tId = uCursor.getLong(tIdIdx)
                        val msgId = uCursor.getLong(idIdx)
                        val body = uCursor.getString(bodyIdx) ?: ""
                        unreadCounts[tId] = (unreadCounts[tId] ?: 0) + 1
                        if (!latestUnreadMessage.containsKey(tId)) {
                            latestUnreadMessage[tId] = Pair(msgId, body)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error querying unread batch", e)
            }

            val latestInboxMessage = mutableMapOf<Long, Pair<Long, String>>() // threadId -> (msgId, body)
            val remainingInboxThreadIds = threadIds.toMutableSet()
            try {
                if (remainingInboxThreadIds.isNotEmpty()) {
                    val inboxCursor = contentResolver.query(
                        Telephony.Sms.Inbox.CONTENT_URI,
                        arrayOf(Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.BODY),
                        null,
                        null,
                        "${Telephony.Sms.DATE} DESC"
                    )
                    inboxCursor?.use { iCursor ->
                        val idIdx = iCursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                        val tIdIdx = iCursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                        val bodyIdx = iCursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                        while (iCursor.moveToNext() && remainingInboxThreadIds.isNotEmpty()) {
                            val tId = iCursor.getLong(tIdIdx)
                            if (remainingInboxThreadIds.remove(tId)) {
                                latestInboxMessage[tId] = Pair(
                                    iCursor.getLong(idIdx),
                                    iCursor.getString(bodyIdx) ?: ""
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error querying latest inbox batch", e)
            }

            val metaIds = LinkedHashSet<Long>()
            latestInboxMessage.values.forEach { metaIds.add(it.first) }
            latestUnreadMessage.values.forEach { metaIds.add(it.first) }
            val spamMetaMap = dbHelper.getSpamMetaMapForIds(metaIds)
            val pendingSpamMarks = mutableListOf<SpamMetaWrite>()
            val evaluatedActions = mutableMapOf<Long, FilterAction>()

            val needsFilterEval =
                latestInboxMessage.values.any { it.first !in spamMetaMap } ||
                    latestUnreadMessage.values.any { it.first !in spamMetaMap }

            var preparedRules: PreparedFilterRules? = null
            var senderPrefs = emptyMap<String, SenderPreference>()
            if (needsFilterEval) {
                val cache = FilterRulesCache.getInstance(dbHelper)
                preparedRules = cache.preparedRules()
                senderPrefs = cache.senderPreferences()
            }

            fun resolveInboxAction(msgId: Long, address: String, body: String, isContact: Boolean): FilterAction {
                evaluatedActions[msgId]?.let { return it }
                val meta = spamMetaMap[msgId]
                val action = if (meta != null) {
                    if (userPreferences.noSpamForContacts && isContact && meta.action == FilterAction.SPAM) {
                        FilterAction.NORMAL
                    } else {
                        meta.action
                    }
                } else {
                    val prepared = preparedRules
                    if (prepared == null) {
                        FilterAction.NORMAL
                    } else {
                        val pref = senderPrefs[PhoneNumberKeys.canonical(address)]
                            ?: PhoneNumberKeys.lookupValue(senderPrefs, address)
                        val eval = SmsFilterEngine.evaluateMessage(
                            sender = address,
                            body = body,
                            prepared = prepared,
                            senderPreference = pref,
                            isContact = isContact,
                            noSpamForContacts = userPreferences.noSpamForContacts
                        )
                        if (eval.action != FilterAction.NORMAL) {
                            pendingSpamMarks.add(
                                SpamMetaWrite(
                                    messageId = msgId,
                                    address = address,
                                    matchedRuleName = eval.matchedRuleName,
                                    action = eval.action
                                )
                            )
                        }
                        eval.action
                    }
                }
                evaluatedActions[msgId] = action
                return action
            }

            val threadSubIds = mutableMapOf<Long, Int>()
            val remainingThreadIdsForSub = threadIds.toMutableSet()
            try {
                if (remainingThreadIdsForSub.isNotEmpty()) {
                    val subCursor = contentResolver.query(
                        Telephony.Sms.CONTENT_URI,
                        arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.SUBSCRIPTION_ID),
                        null, null,
                        "${Telephony.Sms.DATE} DESC"
                    )
                    subCursor?.use { sCursor ->
                        val tIdIdx = sCursor.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                        val subIdIdx = sCursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                        while (sCursor.moveToNext() && remainingThreadIdsForSub.isNotEmpty()) {
                            val tId = sCursor.getLong(tIdIdx)
                            if (tId in remainingThreadIdsForSub) {
                                val subId = if (subIdIdx >= 0 && !sCursor.isNull(subIdIdx)) {
                                    sCursor.getInt(subIdIdx)
                                } else {
                                    SubscriptionManager.INVALID_SUBSCRIPTION_ID
                                }
                                if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && subId >= 0) {
                                    threadSubIds[tId] = subId
                                    remainingThreadIdsForSub.remove(tId)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error querying thread SIM subscriptions", e)
            }

            val cache = FilterRulesCache.getInstance(dbHelper)
            val allSenderPrefs = cache.senderPreferences()
            val allDrafts = dbHelper.getAllDrafts()
            val allDraftsByAddress = dbHelper.getAllDraftsByAddress()
            val markedUnreadIds = dbHelper.getMarkedUnreadThreadIds()
            val markedUnreadAddresses = dbHelper.getMarkedUnreadAddresses()

            for (row in threadRows) {
                val threadId = row.threadId
                val address = resolveRecipientAddress(row.recipientIds, canonicalAddresses)
                val contactDetail = PhoneNumberKeys.lookupValue(contactDetails, address)
                val contactName = contactDetail?.name ?: PhoneNumberKeys.lookup(contactNames, address)
                val isContact = !contactName.isNullOrBlank()
                val photoUri = contactDetail?.photoUri
                val contactLookupUri = contactDetail?.lookupUri

                val canonicalAddr = PhoneNumberKeys.canonical(address)
                val senderPref = allSenderPrefs[canonicalAddr] ?: PhoneNumberKeys.lookupValue(allSenderPrefs, address)
                val isMuted = senderPref?.defaultAction == FilterAction.SILENT
                val draft = allDrafts[threadId] ?: allDraftsByAddress[canonicalAddr]
                val isMarkedUnread = threadId in markedUnreadIds || (canonicalAddr.isNotBlank() && canonicalAddr in markedUnreadAddresses)

                val unreadCount = unreadCounts[threadId] ?: 0
                val lastInbox = latestInboxMessage[threadId]
                val lastMessageAction = if (lastInbox != null) {
                    resolveInboxAction(lastInbox.first, address, lastInbox.second, isContact)
                } else {
                    FilterAction.NORMAL
                }
                val isUnreadSpam = unreadCount > 0 && latestUnreadMessage[threadId]?.let { latest ->
                    resolveInboxAction(latest.first, address, latest.second, isContact) == FilterAction.SPAM
                } == true

                if (IncomingSmsPolicy.isGhostConversation(address, row.snippet)) {
                    continue
                }

                val subId = threadSubIds[threadId] ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID

                threads.add(
                    ConversationThread(
                        threadId = threadId,
                        address = address,
                        contactName = contactName,
                        snippet = row.snippet,
                        date = row.date,
                        messageCount = row.messageCount,
                        unreadCount = unreadCount,
                        hasSpam = lastMessageAction == FilterAction.SPAM || isUnreadSpam,
                        isUnreadSpam = isUnreadSpam,
                        lastMessageAction = lastMessageAction,
                        subId = subId,
                        photoUri = photoUri,
                        contactLookupUri = contactLookupUri,
                        isMuted = isMuted,
                        draft = draft,
                        isMarkedUnread = isMarkedUnread
                    )
                )
            }

            if (pendingSpamMarks.isNotEmpty()) {
                dbHelper.saveMessagesFilterMeta(pendingSpamMarks)
            }
            if (threadsCursorOk) {
                dbHelper.replaceCachedThreads(threads)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error reading threads", e)
            throw e
        }

        threads
    }

    suspend fun getMessagesForThread(
        threadId: Long,
        address: String,
        beforeDate: Long? = null,
        limit: Int = 100
    ): List<SmsMessage> = withContext(Dispatchers.IO) {
        val messages = mutableListOf<SmsMessage>()
        val contentResolver = context.contentResolver
        val uri = Telephony.Sms.CONTENT_URI

        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS,
            Telephony.Sms.SUBSCRIPTION_ID
        )

        val effectiveThreadId = if (threadId <= 0 && address.isNotBlank()) {
            getOrCreateThreadId(address)
        } else {
            threadId
        }

        val selection: String
        val selectionArgs: Array<String>
        if (effectiveThreadId > 0) {
            if (beforeDate != null) {
                selection = "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.DATE} < ?"
                selectionArgs = arrayOf(effectiveThreadId.toString(), beforeDate.toString())
            } else {
                selection = "${Telephony.Sms.THREAD_ID} = ?"
                selectionArgs = arrayOf(effectiveThreadId.toString())
            }
        } else {
            val candidateAddrs = (PhoneNumberKeys.keys(address) + address).filter { it.isNotBlank() }.distinct()
            val placeholders = candidateAddrs.joinToString(",") { "?" }
            if (beforeDate != null) {
                selection = "${Telephony.Sms.ADDRESS} IN ($placeholders) AND ${Telephony.Sms.DATE} < ?"
                selectionArgs = (candidateAddrs + beforeDate.toString()).toTypedArray()
            } else {
                selection = "${Telephony.Sms.ADDRESS} IN ($placeholders)"
                selectionArgs = candidateAddrs.toTypedArray()
            }
        }

        try {
            val rawRows = mutableListOf<RawSmsRow>()
            val cursor = contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC"
            )

            cursor?.use {
                val idIdx = it.getColumnIndexOrThrow(Telephony.Sms._ID)
                val threadIdIdx = it.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                val addrIdx = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIdx = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIdx = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val typeIdx = it.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val readIdx = it.getColumnIndexOrThrow(Telephony.Sms.READ)
                val statusIdx = it.getColumnIndexOrThrow(Telephony.Sms.STATUS)
                val subIdIdx = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                while (it.moveToNext() && rawRows.size < limit) {
                    val addr = it.getString(addrIdx) ?: address
                    val body = it.getString(bodyIdx) ?: ""
                    if (IncomingSmsPolicy.isGhostConversation(addr, body)) {
                        continue
                    }
                    val subId = if (subIdIdx >= 0 && !it.isNull(subIdIdx)) {
                        it.getInt(subIdIdx)
                    } else {
                        SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    }
                    rawRows.add(
                        RawSmsRow(
                            id = it.getLong(idIdx),
                            threadId = it.getLong(threadIdIdx),
                            address = addr,
                            body = body,
                            date = it.getLong(dateIdx),
                            type = it.getInt(typeIdx),
                            read = it.getInt(readIdx) == 1,
                            status = it.getInt(statusIdx),
                            subId = subId
                        )
                    )
                }
            }

            messages.addAll(hydrateRawMessages(rawRows, address))
        } catch (e: Exception) {
            Log.e(TAG, "Error reading messages for thread $threadId", e)
        }

        messages.reverse()
        messages
    }

    private suspend fun hydrateRawMessages(
        rawRows: List<RawSmsRow>,
        fallbackAddress: String
    ): List<SmsMessage> {
        if (rawRows.isEmpty()) return emptyList()
        val spamMeta = dbHelper.getSpamMetaMapForIds(rawRows.map { it.id })
        val cache = FilterRulesCache.getInstance(dbHelper)
        val preparedRules = cache.preparedRules()
        val senderPref = cache.senderPreference(fallbackAddress)
        val pendingSpamMarks = mutableListOf<SpamMetaWrite>()
        val isContact = !resolveContactName(fallbackAddress).isNullOrBlank()
        val hydrated = ArrayList<SmsMessage>(rawRows.size)

        for (row in rawRows) {
            val meta = spamMeta[row.id]
            val isSpam: Boolean
            val matchedRule: String?
            val isRevealed: Boolean

            if (meta != null) {
                isSpam = if (userPreferences.noSpamForContacts && isContact) false else meta.action == FilterAction.SPAM
                matchedRule = meta.matchedRuleName
                isRevealed = meta.isRevealed
            } else if (row.type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                val eval = SmsFilterEngine.evaluateMessage(
                    sender = row.address,
                    body = row.body,
                    prepared = preparedRules,
                    senderPreference = senderPref,
                    isContact = isContact,
                    noSpamForContacts = userPreferences.noSpamForContacts
                )
                isSpam = eval.action == FilterAction.SPAM
                matchedRule = eval.matchedRuleName
                isRevealed = false
                if (eval.action != FilterAction.NORMAL) {
                    pendingSpamMarks.add(
                        SpamMetaWrite(
                            messageId = row.id,
                            address = row.address,
                            matchedRuleName = matchedRule,
                            action = eval.action
                        )
                    )
                }
            } else {
                isSpam = false
                matchedRule = null
                isRevealed = false
            }

            hydrated.add(
                SmsMessage(
                    id = row.id,
                    threadId = row.threadId,
                    address = row.address,
                    body = row.body,
                    date = row.date,
                    type = row.type,
                    read = row.read,
                    isSpam = isSpam,
                    matchedRuleName = matchedRule,
                    isRevealed = isRevealed,
                    status = row.status,
                    subId = row.subId
                )
            )
        }

        if (pendingSpamMarks.isNotEmpty()) {
            dbHelper.saveMessagesFilterMeta(pendingSpamMarks)
        }
        return hydrated
    }

    /**
     * Fetches a thread's messages around [targetDate] / [targetMessageId] so jumping to a
     * very old search match completes in 1-2 queries instead of dozens of serial pages.
     *
     * If the gap between [targetDate] and [existingOldestDate] is <= [maxContiguousNewer],
     * the returned messages are continuous with the already-loaded list. Otherwise a
     * centered window is returned with `hasMoreNewer = true` and `isContinuousWithLatest = false`.
     */
    suspend fun getMessagesForThreadAround(
        threadId: Long,
        address: String,
        targetMessageId: Long,
        targetDate: Long?,
        existingOldestDate: Long? = null,
        maxContiguousNewer: Int = 1500,
        contextCount: Int = 50
    ): ThreadMessageWindow = withContext(Dispatchers.IO) {
        val contentResolver = context.contentResolver
        val uri = Telephony.Sms.CONTENT_URI
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS,
            Telephony.Sms.SUBSCRIPTION_ID
        )

        val effectiveThreadId = if (threadId <= 0 && address.isNotBlank()) {
            getOrCreateThreadId(address)
        } else {
            threadId
        }

        val (scopeSelection, scopeArgs) = buildThreadScopeSelection(effectiveThreadId, address)
        if (scopeArgs.isEmpty()) {
            return@withContext ThreadMessageWindow(emptyList(), hasMoreOlder = false, hasMoreNewer = false, isContinuousWithLatest = true)
        }

        // Resolve targetDate if caller only knew the messageId (e.g. from external navigation)
        val resolvedTargetDate = targetDate ?: try {
            contentResolver.query(
                uri,
                arrayOf(Telephony.Sms.DATE),
                "${Telephony.Sms._ID} = ?",
                arrayOf(targetMessageId.toString()),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve date for target message $targetMessageId", e)
            null
        } ?: return@withContext ThreadMessageWindow(emptyList(), hasMoreOlder = false, hasMoreNewer = false, isContinuousWithLatest = true)

        fun readRows(
            extraSelection: String,
            extraArgs: Array<String>,
            sortOrder: String,
            limit: Int
        ): List<RawSmsRow> {
            val rows = mutableListOf<RawSmsRow>()
            val selection = "$scopeSelection AND $extraSelection"
            val args = scopeArgs + extraArgs
            val queryUri = uri.buildUpon().appendQueryParameter("limit", (limit + 20).toString()).build()
            val cursor = try {
                contentResolver.query(queryUri, projection, selection, args, sortOrder)
            } catch (_: Exception) {
                contentResolver.query(uri, projection, selection, args, sortOrder)
            }
            cursor?.use {
                val idIdx = it.getColumnIndexOrThrow(Telephony.Sms._ID)
                val threadIdIdx = it.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                val addrIdx = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIdx = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIdx = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val typeIdx = it.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val readIdx = it.getColumnIndexOrThrow(Telephony.Sms.READ)
                val statusIdx = it.getColumnIndexOrThrow(Telephony.Sms.STATUS)
                val subIdIdx = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                while (it.moveToNext() && rows.size < limit) {
                    val addr = it.getString(addrIdx) ?: address
                    val body = it.getString(bodyIdx) ?: ""
                    if (IncomingSmsPolicy.isGhostConversation(addr, body)) continue
                    val subId = if (subIdIdx >= 0 && !it.isNull(subIdIdx)) {
                        it.getInt(subIdIdx)
                    } else {
                        SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    }
                    rows.add(
                        RawSmsRow(
                            id = it.getLong(idIdx),
                            threadId = it.getLong(threadIdIdx),
                            address = addr,
                            body = body,
                            date = it.getLong(dateIdx),
                            type = it.getInt(typeIdx),
                            read = it.getInt(readIdx) == 1,
                            status = it.getInt(statusIdx),
                            subId = subId
                        )
                    )
                }
            }
            return rows
        }

        try {
            val targetDateArg = resolvedTargetDate.toString()
            val targetIdArg = targetMessageId.toString()
            // Older side using (date, _id) tuple so timestamp ties never drop targetMessageId
            val olderRows = readRows(
                extraSelection = "(${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} <= ?))",
                extraArgs = arrayOf(targetDateArg, targetDateArg, targetIdArg),
                sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
                limit = contextCount + 1
            )
            val hasMoreOlder = olderRows.size > contextCount

            // Newer side: try loading continuously up to existingOldestDate (or latest)
            val newerBaseSelection = "(${Telephony.Sms.DATE} > ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} >= ?))"
            val newerSelection: String
            val newerArgs: Array<String>
            if (existingOldestDate != null) {
                newerSelection = "$newerBaseSelection AND ${Telephony.Sms.DATE} <= ?"
                newerArgs = arrayOf(targetDateArg, targetDateArg, targetIdArg, existingOldestDate.toString())
            } else {
                newerSelection = newerBaseSelection
                newerArgs = arrayOf(targetDateArg, targetDateArg, targetIdArg)
            }

            val contiguousNewer = readRows(
                extraSelection = newerSelection,
                extraArgs = newerArgs,
                sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
                limit = maxContiguousNewer + 1
            )

            val byId = LinkedHashMap<Long, RawSmsRow>()
            val isContinuous: Boolean
            val hasMoreNewer: Boolean

            if (contiguousNewer.size <= maxContiguousNewer) {
                for (row in contiguousNewer) byId[row.id] = row
                for (row in olderRows) byId.putIfAbsent(row.id, row)
                isContinuous = true
                hasMoreNewer = false
            } else {
                // Huge gap: load a fast centered window instead of pulling thousands of rows
                val windowNewer = readRows(
                    extraSelection = newerBaseSelection,
                    extraArgs = arrayOf(targetDateArg, targetDateArg, targetIdArg),
                    sortOrder = "${Telephony.Sms.DATE} ASC, ${Telephony.Sms._ID} ASC",
                    limit = contextCount + 1
                )
                for (row in olderRows) byId[row.id] = row
                for (row in windowNewer) byId.putIfAbsent(row.id, row)
                isContinuous = false
                hasMoreNewer = true
            }

            val sortedRows = byId.values.sortedWith(
                compareBy<RawSmsRow> { it.date }.thenBy { it.id }
            )
            val hydrated = hydrateRawMessages(sortedRows, address)
            ThreadMessageWindow(
                messages = hydrated,
                hasMoreOlder = hasMoreOlder,
                hasMoreNewer = hasMoreNewer,
                isContinuousWithLatest = isContinuous
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error loading window around message $targetMessageId for thread $threadId", e)
            ThreadMessageWindow(emptyList(), hasMoreOlder = true, hasMoreNewer = false, isContinuousWithLatest = true)
        }
    }

    private fun buildThreadScopeSelection(threadId: Long, address: String): Pair<String, Array<String>> {
        if (threadId > 0L) {
            return "${Telephony.Sms.THREAD_ID} = ?" to arrayOf(threadId.toString())
        }
        val candidateAddrs = (PhoneNumberKeys.keys(address) + address).filter { it.isNotBlank() }.distinct()
        if (candidateAddrs.isEmpty()) return "" to emptyArray()
        val placeholders = candidateAddrs.joinToString(",") { "?" }
        return "${Telephony.Sms.ADDRESS} IN ($placeholders)" to candidateAddrs.toTypedArray()
    }

    suspend fun getLatestMessageSubId(
        address: String,
        threadId: Long = 0L,
        activeSubIds: Set<Int>? = null
    ): Int? {
        try {
            val effectiveThreadId = if (threadId > 0L) {
                threadId
            } else if (address.isNotBlank()) {
                getOrCreateThreadId(address)
            } else {
                0L
            }

            val selection: String
            val selectionArgs: Array<String>
            if (effectiveThreadId > 0L) {
                selection = "${Telephony.Sms.THREAD_ID} = ?"
                selectionArgs = arrayOf(effectiveThreadId.toString())
            } else {
                val candidateAddrs = (PhoneNumberKeys.keys(address) + address).filter { it.isNotBlank() }.distinct()
                val placeholders = candidateAddrs.joinToString(",") { "?" }
                selection = "${Telephony.Sms.ADDRESS} IN ($placeholders)"
                selectionArgs = candidateAddrs.toTypedArray()
            }

            val cursor = context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.SUBSCRIPTION_ID),
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC"
            )
            var firstValidSubId: Int? = null
            cursor?.use {
                val subIdIdx = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                if (subIdIdx >= 0) {
                    while (it.moveToNext()) {
                        if (!it.isNull(subIdIdx)) {
                            val id = it.getInt(subIdIdx)
                            if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID && id >= 0) {
                                if (activeSubIds == null || activeSubIds.isEmpty() || id in activeSubIds) {
                                    return id
                                }
                                if (firstValidSubId == null) {
                                    firstValidSubId = id
                                }
                            }
                        }
                    }
                }
            }
            if (firstValidSubId != null) return firstValidSubId
        } catch (e: Exception) {
            Log.w(TAG, "Could not query latest message subId for ${PhoneNumberKeys.redact(address)}", e)
        }
        return null
    }

    suspend fun sendSms(
        address: String,
        body: String,
        subscriptionId: Int? = null,
        threadId: Long = 0L,
        fallbackSubId: Int? = null,
        waitForAck: Boolean = true
    ): SendSmsResult = withContext(Dispatchers.IO) {
        if (address.isBlank() || body.isBlank()) {
            return@withContext SendSmsResult(sent = false, storedInProvider = false)
        }

        val activeSims = simRepository.getActiveSims()
        val defaultSubId = simRepository.getDefaultSmsSubscriptionId()

        val targetSubId = if (subscriptionId != null &&
            subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
            subscriptionId >= 0
        ) {
            if (activeSims.isEmpty() || activeSims.any { it.subscriptionId == subscriptionId }) {
                subscriptionId
            } else {
                activeSims.find { it.subscriptionId == defaultSubId }?.subscriptionId
                    ?: activeSims.firstOrNull()?.subscriptionId
                    ?: defaultSubId
            }
        } else {
            val senderPref = dbHelper.getSenderPreference(address)
            val prefSetting = senderPref?.preferredSubId ?: PreferredSimMode.AUTO
            val latestSubId = getLatestMessageSubId(
                address = address,
                threadId = threadId,
                activeSubIds = activeSims.map { it.subscriptionId }.toSet()
            ) ?: fallbackSubId?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID && it >= 0 }
            simRepository.resolveOutgoingSubId(
                preferredSetting = prefSetting,
                latestMessageSubId = latestSubId,
                activeSims = activeSims,
                defaultSubId = defaultSubId
            )
        }

        val smsManager = smsManager(targetSubId)
        val parts = try {
            smsManager.divideMessage(body)
        } catch (e: Exception) {
            Log.e(TAG, "Could not divide message for ${PhoneNumberKeys.redact(address)}", e)
            return@withContext SendSmsResult(sent = false, storedInProvider = false)
        }
        if (parts.isNullOrEmpty()) {
            Log.e(TAG, "Message divided into zero parts for ${PhoneNumberKeys.redact(address)}")
            return@withContext SendSmsResult(sent = false, storedInProvider = false)
        }

        // Insert the Sent row first so the receiver can track STATUS per message.
        var messageId = -1L
        val storedInProvider = try {
            val cv = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, System.currentTimeMillis())
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_PENDING)
                putDefaultSmsSubscription(this, targetSubId)
            }
            val uri = context.contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, cv)
            messageId = uri?.lastPathSegment?.toLongOrNull() ?: -1L
            uri != null
        } catch (e: Exception) {
            Log.w(TAG, "Could not store outgoing SMS in provider for ${PhoneNumberKeys.redact(address)}", e)
            false
        }

        val partCount = parts.size
        val token = if (waitForAck) sendTokenCounter.incrementAndGet() else -1L
        val sentAck = if (waitForAck) SmsSendTracker.register(token, partCount) else null

        fun newIntent(action: String): Intent =
            Intent(context, com.miss.ga.receiver.SmsSentReceiver::class.java).apply {
                this.action = action
                putExtra(SmsSentReceiver.EXTRA_SEND_TOKEN, token)
                putExtra(SmsSentReceiver.EXTRA_MESSAGE_ID, messageId)
                putExtra(SmsSentReceiver.EXTRA_PART_COUNT, partCount)
                putExtra(SmsSentReceiver.EXTRA_ADDRESS, address)
            }

        val sentIntents = parts.map {
            PendingIntent.getBroadcast(
                context,
                uniqueRequestCode(),
                newIntent(SmsSentReceiver.ACTION_SMS_SENT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val deliveryIntents = parts.map {
            PendingIntent.getBroadcast(
                context,
                uniqueRequestCode(),
                newIntent(SmsSentReceiver.ACTION_SMS_DELIVERED),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        try {
            if (partCount > 1) {
                smsManager.sendMultipartTextMessage(
                    address,
                    null,
                    parts,
                    ArrayList(sentIntents),
                    ArrayList(deliveryIntents)
                )
            } else {
                smsManager.sendTextMessage(address, null, body, sentIntents[0], deliveryIntents[0])
            }
        } catch (e: Exception) {
            if (token != -1L) {
                SmsSendTracker.cancel(token)
            }
            markOutgoingFailedIfPending(messageId)
            Log.e(TAG, "Failed to dispatch SMS to ${PhoneNumberKeys.redact(address)}", e)
            return@withContext SendSmsResult(sent = false, storedInProvider = storedInProvider)
        }

        if (!waitForAck || sentAck == null) {
            return@withContext SendSmsResult(sent = true, storedInProvider = storedInProvider)
        }

        // Wait for radio-level acknowledgement; carriers normally ack within seconds.
        val confirmed = runCatching { withTimeoutOrNull(SEND_ACK_TIMEOUT_MS) { sentAck.await() } }.getOrNull() == true
        if (!confirmed) {
            markOutgoingFailedIfPending(messageId)
        }

        SendSmsResult(sent = confirmed, storedInProvider = storedInProvider)
    }

    private fun markOutgoingFailedIfPending(messageId: Long) {
        if (messageId <= 0L) return
        try {
            val values = ContentValues().apply {
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED)
                put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_FAILED)
            }
            context.contentResolver.update(
                ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId),
                values,
                "${Telephony.Sms.TYPE} = ? AND ${Telephony.Sms.STATUS} = ?",
                arrayOf(
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                    Telephony.Sms.STATUS_PENDING.toString()
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not mark outgoing SMS $messageId as failed", e)
        }
    }

    suspend fun markThreadRead(threadId: Long, address: String = "") = withContext(Dispatchers.IO) {
        dbHelper.markThreadRead(threadId, address)
        markThreadsRead(listOf(threadId))
    }

    suspend fun markThreadsRead(threadIds: Collection<Long>) = withContext(Dispatchers.IO) {
        if (threadIds.isEmpty()) return@withContext
        val ids = threadIds.distinct()
        dbHelper.markThreadsRead(ids)
        val values = readAndSeenValues()
        for (threadId in ids) {
            try {
                val convUri = ContentUris.withAppendedId(
                    Telephony.MmsSms.CONTENT_CONVERSATIONS_URI,
                    threadId
                )
                context.contentResolver.update(convUri, values, "${Telephony.Sms.READ} = 0", null)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to mark conversation read $threadId", e)
            }
        }
        try {
            val placeholders = ids.joinToString(",") { "?" }
            val args = ids.map { it.toString() }.toTypedArray()
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                values,
                "${Telephony.Sms.THREAD_ID} IN ($placeholders) AND ${Telephony.Sms.READ} = 0",
                args
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark threads read $ids", e)
        }
        val notificationHelper = NotificationHelper.getInstance(context)
        ids.forEach { notificationHelper.cancelNotification(it) }
    }

    suspend fun markAllMessagesRead() = withContext(Dispatchers.IO) {
        dbHelper.markAllThreadsRead()
        try {
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                readAndSeenValues(),
                "${Telephony.Sms.READ} = 0",
                null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark all messages read", e)
        }
    }

    suspend fun markThreadUnread(threadId: Long, address: String = "") = withContext(Dispatchers.IO) {
        dbHelper.markThreadUnread(threadId, address)
        val values = ContentValues().apply {
            put(Telephony.Sms.READ, 0)
            put(Telephony.Sms.SEEN, 0)
        }
        try {
            val projection = arrayOf(Telephony.Sms._ID)
            val cursor = context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                "${Telephony.Sms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Telephony.Sms.DATE} DESC"
            )
            val latestMsgId = cursor?.use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            if (latestMsgId != null) {
                context.contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    values,
                    "${Telephony.Sms._ID} = ?",
                    arrayOf(latestMsgId.toString())
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mark thread unread $threadId", e)
        }
    }

    suspend fun saveDraft(threadId: Long, address: String, text: String) {
        dbHelper.saveDraft(threadId, address, text)
    }

    suspend fun getDraft(threadId: Long, address: String): String? {
        return dbHelper.getDraft(threadId, address)
    }

    suspend fun clearDraft(threadId: Long, address: String) {
        dbHelper.clearDraft(threadId, address)
    }

    private fun readAndSeenValues(): ContentValues {
        return ContentValues().apply {
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        }
    }

    suspend fun deleteMessage(messageId: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, messageId)
            val rows = context.contentResolver.delete(uri, null, null)
            if (rows > 0) {
                dbHelper.deleteSpamMetaForMessageIds(listOf(messageId))
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete message $messageId", e)
            false
        }
    }

    suspend fun revealSpamMessage(messageId: Long, isRevealed: Boolean) = withContext(Dispatchers.IO) {
        dbHelper.setMessageRevealed(messageId, isRevealed)
    }

    suspend fun markMessageNotSpam(messageId: Long) = withContext(Dispatchers.IO) {
        dbHelper.unmarkSpam(messageId)
    }

    private fun loadCanonicalAddressMap(): Map<String, String> {
        val cached = canonicalCache
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.loadedAt < LOOKUP_CACHE_TTL_MS) {
            return cached.values
        }
        val map = HashMap<String, String>()
        try {
            val uri = Uri.parse("content://mms-sms/canonical-addresses")
            val cursor = context.contentResolver.query(
                uri,
                arrayOf("_id", "address"),
                null, null, null
            )
            cursor?.use {
                val idIdx = it.getColumnIndex("_id")
                val addrIdx = it.getColumnIndex("address")
                if (idIdx < 0 || addrIdx < 0) return map
                while (it.moveToNext()) {
                    val id = it.getString(idIdx) ?: continue
                    map[id] = it.getString(addrIdx) ?: ""
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Batch canonical-address query failed, falling back", e)
        }
        canonicalCache = CachedLookupMap(now, map)
        return map
    }

    private fun loadContactDetailMap(): Map<String, ContactDetail> {
        val cached = contactDetailCache
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.loadedAt < LOOKUP_CACHE_TTL_MS) {
            return cached.values
        }
        val map = HashMap<String, ContactDetail>()
        try {
            val cursor = context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_URI
                ),
                null, null, null
            )
            cursor?.use {
                val contactIdIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val lookupKeyIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                val nameIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val thumbIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                val photoIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_URI)

                while (it.moveToNext()) {
                    val name = if (nameIdx >= 0) it.getString(nameIdx) else null
                    val number = if (numIdx >= 0) it.getString(numIdx) else null
                    if (name.isNullOrBlank() || number.isNullOrBlank()) continue

                    val contactId = if (contactIdIdx >= 0 && !it.isNull(contactIdIdx)) it.getLong(contactIdIdx) else null
                    val lookupKey = if (lookupKeyIdx >= 0) it.getString(lookupKeyIdx) else null
                    val lookupUri = if (contactId != null && !lookupKey.isNullOrBlank()) {
                        ContactsContract.Contacts.getLookupUri(contactId, lookupKey)?.toString()
                    } else null

                    val photoUri = when {
                        thumbIdx >= 0 && !it.isNull(thumbIdx) -> it.getString(thumbIdx)
                        photoIdx >= 0 && !it.isNull(photoIdx) -> it.getString(photoIdx)
                        else -> null
                    }

                    val detail = ContactDetail(name, photoUri, lookupUri)
                    for (key in PhoneNumberKeys.keys(number)) {
                        map.putIfAbsent(key, detail)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Batch contact query failed, falling back", e)
        }
        contactDetailCache = CachedLookupMap(now, map)
        return map
    }

    private fun loadContactNameMap(): Map<String, String> {
        return loadContactDetailMap().mapValues { it.value.name }
    }

    private fun resolveRecipientAddress(
        recipientIds: String,
        canonicalAddresses: Map<String, String> = emptyMap()
    ): String {
        if (recipientIds.isBlank()) return ""
        val ids = recipientIds.split(" ")
        for (id in ids) {
            if (id.isBlank()) continue
            val cached = canonicalAddresses[id]
            if (!cached.isNullOrBlank()) return cached
            try {
                val uri = Uri.parse("content://mms-sms/canonical-address/$id")
                val cursor = context.contentResolver.query(uri, null, null, null, null)
                cursor?.use {
                    if (it.moveToFirst()) {
                        return it.getString(0) ?: ""
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "canonical-address lookup failed", e)
            }
        }
        return recipientIds
    }

    suspend fun deleteThread(threadId: Long): Boolean = deleteThreads(listOf(threadId))

    suspend fun deleteThreads(threadIds: Collection<Long>): Boolean = withContext(Dispatchers.IO) {
        if (threadIds.isEmpty()) return@withContext false
        val ids = threadIds.distinct()
        dbHelper.markThreadsRead(ids)
        val cachedAddresses = dbHelper.getCachedThreadAddresses(ids)
        val addresses = LinkedHashSet<String>()
        for (id in ids) {
            val cached = cachedAddresses[id]?.takeIf { it.isNotBlank() }
            val address = cached ?: lookupSmsAddressForThread(id)
            if (address.isNotBlank()) addresses.add(address)
        }

        var smsOk = true
        try {
            for (chunk in ids.chunked(SQLITE_IN_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                context.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms.THREAD_ID} IN ($placeholders)",
                    args
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete SMS for threads $ids", e)
            smsOk = false
        }

        for (id in ids) {
            try {
                val threadUri = ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, id)
                context.contentResolver.delete(threadUri, null, null)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete thread record $id", e)
            }
        }

        for (address in addresses) {
            try {
                dbHelper.deleteSpamMetaForAddress(address)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete spam meta for ${PhoneNumberKeys.redact(address)}", e)
            }
        }

        smsOk
    }

    suspend fun getAddressForThread(threadId: Long): String = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext ""
        val fromSms = lookupSmsAddressForThread(threadId)
        if (fromSms.isNotBlank()) return@withContext fromSms
        try {
            dbHelper.getCachedThreadAddresses(listOf(threadId))[threadId].orEmpty().trim()
        } catch (e: Exception) {
            Log.w(TAG, "Could not look up cached address for thread $threadId", e)
            ""
        }
    }

    private fun lookupSmsAddressForThread(threadId: Long): String {
        return try {
            val cursor = context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS),
                "${Telephony.Sms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Telephony.Sms.DATE} DESC"
            )
            cursor?.use {
                val addrIdx = it.getColumnIndex(Telephony.Sms.ADDRESS)
                if (addrIdx >= 0) {
                    while (it.moveToNext()) {
                        val candidate = it.getString(addrIdx)?.trim()
                        if (!candidate.isNullOrEmpty()) {
                            return candidate
                        }
                    }
                }
                ""
            } ?: ""
        } catch (e: Exception) {
            Log.w(TAG, "Could not look up address for thread $threadId", e)
            ""
        }
    }

    suspend fun searchAllMessages(query: String): List<SearchMessageResult> =
        searchMessages(query = query, filter = SearchFilter.ALL).results

    /**
     * Optimized general message search supporting:
     * - Persian/Arabic letter, diacritic, ZWNJ, and digit normalization
     * - Escaped SQLite LIKE patterns (with safe fallback if an OEM provider rejects ESCAPE)
     * - Contact name resolution so searching a contact name also finds their messages
     * - Empty-query quick filter browsing (UNREAD, OTP, LINKS, SENT, SPAM)
     */
    suspend fun searchMessages(
        query: String,
        filter: SearchFilter = SearchFilter.ALL,
        limit: Int = SEARCH_RESULT_LIMIT
    ): MessageSearchResponse = withContext(Dispatchers.IO) {
        val trimmedQuery = query.trim()
        val isFilterBrowse = trimmedQuery.isEmpty() && filter != SearchFilter.ALL
        if (!isFilterBrowse && trimmedQuery.length < 2) {
            return@withContext MessageSearchResponse(emptyList(), isCapped = false)
        }

        val contentResolver = context.contentResolver
        val scanLimit = if (isFilterBrowse || filter != SearchFilter.ALL) {
            FILTER_BROWSE_SCAN_LIMIT
        } else {
            limit * 4
        }
        val uri = Telephony.Sms.CONTENT_URI.buildUpon()
            .appendQueryParameter("limit", scanLimit.toString())
            .build()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.READ,
            Telephony.Sms.TYPE,
            Telephony.Sms.SUBSCRIPTION_ID
        )

        try {
            val contactDetails = loadContactDetailMap()
            val contactNames = contactDetails.mapValues { it.value.name }

            val matchingContactAddresses = if (trimmedQuery.length >= 2) {
                contactDetails.entries
                    .asSequence()
                    .filter { SearchTextUtils.containsNormalized(it.value.name, trimmedQuery) }
                    .map { entry ->
                        val digits = PhoneNumberKeys.digitsOnly(entry.key)
                        if (digits.length >= 10) digits.takeLast(10) else entry.key
                    }
                    .filter { it.length >= 3 }
                    .distinct()
                    .take(MAX_CONTACT_ADDRESS_CLAUSES)
                    .toList()
            } else {
                emptyList()
            }

            val queryDigits = PhoneNumberKeys.digitsOnly(trimmedQuery)
            val phoneSearchKeys = if (queryDigits.length >= 4 && trimmedQuery.none { it.isLetter() }) {
                PhoneNumberKeys.keys(queryDigits).filter { it.length >= 4 }.take(6)
            } else {
                emptyList()
            }

            fun runQuery(useEscape: Boolean): Pair<MutableList<SearchHit>, Boolean> {
                val (selection, selectionArgs) = buildGlobalSearchSelection(
                    trimmedQuery = trimmedQuery,
                    filter = filter,
                    matchingContactAddresses = matchingContactAddresses,
                    phoneSearchKeys = phoneSearchKeys,
                    useEscape = useEscape
                )
                val queryUri = if (useEscape) uri else Telephony.Sms.CONTENT_URI
                val cursor = contentResolver.query(
                    queryUri,
                    projection,
                    selection,
                    selectionArgs,
                    "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC"
                )
                val hits = mutableListOf<SearchHit>()
                var scanned = 0
                val rawHitCap = if (
                    filter == SearchFilter.SPAM ||
                    filter == SearchFilter.CONTACTS ||
                    filter == SearchFilter.UNREAD
                ) {
                    scanLimit
                } else {
                    limit + 1
                }
                cursor?.use {
                    val idIdx = it.getColumnIndexOrThrow(Telephony.Sms._ID)
                    val threadIdIdx = it.getColumnIndexOrThrow(Telephony.Sms.THREAD_ID)
                    val addrIdx = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                    val bodyIdx = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                    val dateIdx = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                    val readIdx = it.getColumnIndexOrThrow(Telephony.Sms.READ)
                    val typeIdx = it.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                    val subIdIdx = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                    while (it.moveToNext() && hits.size < rawHitCap && scanned < scanLimit) {
                        scanned++
                        var threadId = it.getLong(threadIdIdx)
                        val address = it.getString(addrIdx) ?: ""
                        val body = it.getString(bodyIdx) ?: ""
                        val read = it.getInt(readIdx) == 1
                        val type = it.getInt(typeIdx)
                        val subId = if (subIdIdx >= 0 && !it.isNull(subIdIdx)) {
                            it.getInt(subIdIdx)
                        } else {
                            SubscriptionManager.INVALID_SUBSCRIPTION_ID
                        }
                        if (IncomingSmsPolicy.isGhostConversation(address, body)) continue

                        // Fast pre-filters before allocating spam/contact checks
                        when (filter) {
                            SearchFilter.UNREAD -> if (read || type != Telephony.Sms.MESSAGE_TYPE_INBOX) continue
                            SearchFilter.SENT -> if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) continue
                            SearchFilter.OTP -> if (OtpExtractor.extractOtp(body) == null) continue
                            SearchFilter.LINKS -> if (LinkUtils.extractLinks(body).isEmpty()) continue
                            else -> Unit
                        }

                        if (trimmedQuery.length >= 2) {
                            val detail = PhoneNumberKeys.lookupValue(contactDetails, address)
                            val contactName = detail?.name ?: PhoneNumberKeys.lookup(contactNames, address)
                            val bodyMatch = SearchTextUtils.containsNormalized(body, trimmedQuery)
                            val addrMatch = SearchTextUtils.containsNormalized(address, trimmedQuery) ||
                                SearchTextUtils.containsNormalized(PhoneNumberKeys.canonical(address), trimmedQuery) ||
                                (phoneSearchKeys.isNotEmpty() && PhoneNumberKeys.digitsOnly(address).let { addrDigits ->
                                    phoneSearchKeys.any { key -> addrDigits.contains(key) }
                                })
                            val contactMatch = contactName != null &&
                                SearchTextUtils.containsNormalized(contactName, trimmedQuery)
                            if (!bodyMatch && !addrMatch && !contactMatch) continue
                        }

                        if (threadId <= 0 && address.isNotBlank()) {
                            threadId = try {
                                Telephony.Threads.getOrCreateThreadId(context, address)
                            } catch (_: Exception) {
                                0L
                            }
                        }
                        hits.add(
                            SearchHit(
                                messageId = it.getLong(idIdx),
                                threadId = threadId,
                                address = address,
                                body = body,
                                date = it.getLong(dateIdx),
                                read = read,
                                type = type,
                                subId = subId
                            )
                        )
                    }
                }
                return hits to (scanned >= scanLimit)
            }

            val (hits, hitScanLimit) = try {
                runQuery(useEscape = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Escaped LIKE search query failed, retrying without ESCAPE", e)
                runQuery(useEscape = false)
            }

            val spamMetaMap = dbHelper.getSpamMetaMapForIds(hits.map { it.messageId })
            val pendingSpamMarks = mutableListOf<SpamMetaWrite>()
            val needsFilterEval = hits.any { hit ->
                hit.type == Telephony.Sms.MESSAGE_TYPE_INBOX && hit.messageId !in spamMetaMap
            }

            var preparedRules: PreparedFilterRules? = null
            var senderPrefs = emptyMap<String, SenderPreference>()
            if (needsFilterEval) {
                val cache = FilterRulesCache.getInstance(dbHelper)
                preparedRules = cache.preparedRules()
                senderPrefs = cache.senderPreferences()
            }

            val results = ArrayList<SearchMessageResult>(hits.size.coerceAtMost(limit))
            for (hit in hits) {
                val detail = PhoneNumberKeys.lookupValue(contactDetails, hit.address)
                val contactName = detail?.name ?: PhoneNumberKeys.lookup(contactNames, hit.address)
                val isContact = !contactName.isNullOrBlank()
                if (filter == SearchFilter.CONTACTS && !isContact) continue

                val meta = spamMetaMap[hit.messageId]
                val isSpam = if (meta != null) {
                    if (userPreferences.noSpamForContacts && isContact) false else meta.action == FilterAction.SPAM
                } else if (hit.type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                    val prepared = preparedRules
                    if (prepared == null) {
                        false
                    } else {
                        val pref = senderPrefs[PhoneNumberKeys.canonical(hit.address)]
                            ?: PhoneNumberKeys.lookupValue(senderPrefs, hit.address)
                        val eval = SmsFilterEngine.evaluateMessage(
                            sender = hit.address,
                            body = hit.body,
                            prepared = prepared,
                            senderPreference = pref,
                            isContact = isContact,
                            noSpamForContacts = userPreferences.noSpamForContacts
                        )
                        if (eval.action != FilterAction.NORMAL) {
                            pendingSpamMarks.add(
                                SpamMetaWrite(
                                    messageId = hit.messageId,
                                    address = hit.address,
                                    matchedRuleName = eval.matchedRuleName,
                                    action = eval.action
                                )
                            )
                        }
                        eval.action == FilterAction.SPAM
                    }
                } else {
                    false
                }

                if (filter == SearchFilter.SPAM && !isSpam) continue
                if (filter == SearchFilter.UNREAD && isSpam) continue

                results.add(
                    SearchMessageResult(
                        messageId = hit.messageId,
                        threadId = hit.threadId,
                        address = hit.address,
                        contactName = contactName,
                        body = hit.body,
                        date = hit.date,
                        read = hit.read,
                        type = hit.type,
                        isSpam = isSpam,
                        subId = hit.subId,
                        photoUri = detail?.photoUri,
                        contactLookupUri = detail?.lookupUri
                    )
                )
                if (results.size > limit) break
            }

            if (pendingSpamMarks.isNotEmpty()) {
                dbHelper.saveMessagesFilterMeta(pendingSpamMarks)
            }

            val isCapped = isSearchResultCapped(results.size, limit, hitScanLimit)
            val trimmedResults = if (results.size > limit) results.take(limit) else results
            MessageSearchResponse(trimmedResults, isCapped = isCapped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error searching all messages for query: $query", e)
            MessageSearchResponse(emptyList(), isCapped = false)
        }
    }

    private fun buildGlobalSearchSelection(
        trimmedQuery: String,
        filter: SearchFilter,
        matchingContactAddresses: List<String>,
        phoneSearchKeys: List<String>,
        useEscape: Boolean
    ): Pair<String?, Array<String>?> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()

        when (filter) {
            SearchFilter.UNREAD -> clauses.add(
                "${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}"
            )
            SearchFilter.SENT -> clauses.add(
                "${Telephony.Sms.TYPE} IN (${Telephony.Sms.MESSAGE_TYPE_SENT},${Telephony.Sms.MESSAGE_TYPE_OUTBOX},${Telephony.Sms.MESSAGE_TYPE_FAILED},${Telephony.Sms.MESSAGE_TYPE_QUEUED})"
            )
            SearchFilter.SPAM -> clauses.add("${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}")
            SearchFilter.LINKS -> if (trimmedQuery.isEmpty()) {
                clauses.add(
                    "(${Telephony.Sms.BODY} LIKE '%http%' OR ${Telephony.Sms.BODY} LIKE '%www.%' OR ${Telephony.Sms.BODY} LIKE '%.%')"
                )
            }
            else -> Unit
        }

        if (trimmedQuery.length >= 2) {
            val escapeClause = if (useEscape) " ESCAPE '\\'" else ""
            val variants = SearchTextUtils.buildLikeVariants(trimmedQuery)
            val queryClauses = mutableListOf<String>()
            for (variant in variants) {
                val pattern = if (useEscape) {
                    "%${SearchTextUtils.escapeLikePattern(variant)}%"
                } else {
                    "%$variant%"
                }
                queryClauses.add("${Telephony.Sms.BODY} LIKE ?$escapeClause")
                args.add(pattern)
                queryClauses.add("${Telephony.Sms.ADDRESS} LIKE ?$escapeClause")
                args.add(pattern)
            }
            for (phoneKey in phoneSearchKeys) {
                val pattern = if (useEscape) {
                    "%${SearchTextUtils.escapeLikePattern(phoneKey)}%"
                } else {
                    "%$phoneKey%"
                }
                queryClauses.add("${Telephony.Sms.ADDRESS} LIKE ?$escapeClause")
                args.add(pattern)
            }
            for (contactAddr in matchingContactAddresses) {
                val pattern = if (useEscape) {
                    "%${SearchTextUtils.escapeLikePattern(contactAddr)}%"
                } else {
                    "%$contactAddr%"
                }
                queryClauses.add("${Telephony.Sms.ADDRESS} LIKE ?$escapeClause")
                args.add(pattern)
            }
            if (queryClauses.isNotEmpty()) {
                clauses.add("(${queryClauses.joinToString(" OR ")})")
            }
        }

        return if (clauses.isEmpty()) {
            null to null
        } else {
            clauses.joinToString(" AND ") to args.toTypedArray()
        }
    }

    /**
     * Searches messages inside a single conversation thread (newest first).
     * Supports 1+ character queries and Persian/Arabic/digit/ZWNJ normalization.
     */
    suspend fun searchMessagesInThread(
        threadId: Long,
        address: String,
        query: String,
        limit: Int = IN_THREAD_SEARCH_LIMIT
    ): ThreadSearchResponse = withContext(Dispatchers.IO) {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            return@withContext ThreadSearchResponse(emptyList(), isCapped = false)
        }

        val effectiveThreadId = if (threadId <= 0L && address.isNotBlank()) {
            getOrCreateThreadId(address)
        } else {
            threadId
        }
        val (scopeSelection, scopeArgs) = buildThreadScopeSelection(effectiveThreadId, address)
        if (scopeArgs.isEmpty()) {
            return@withContext ThreadSearchResponse(emptyList(), isCapped = false)
        }

        val contentResolver = context.contentResolver
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.SUBSCRIPTION_ID
        )

        // If query contains non-ASCII chars or spaces/ZWNJ, scan the thread directly (capped) so
        // Persian/Arabic Alef/ZWNJ/diacritic variations achieve 100% recall inside the chat.
        val hasUnicodeOrSpacing = trimmedQuery.any { it.code > 127 || it.isWhitespace() }

        fun queryThreadRows(useSqlLike: Boolean, useEscape: Boolean): Pair<MutableList<ThreadSearchHit>, Boolean> {
            val selection: String
            val selectionArgs: Array<String>
            if (useSqlLike) {
                val escapeClause = if (useEscape) " ESCAPE '\\'" else ""
                val variants = SearchTextUtils.buildLikeVariants(trimmedQuery)
                val likeClauses = variants.map { "${Telephony.Sms.BODY} LIKE ?$escapeClause" }
                val likeArgs = variants.map { variant ->
                    if (useEscape) "%${SearchTextUtils.escapeLikePattern(variant)}%" else "%$variant%"
                }
                selection = "$scopeSelection AND (${likeClauses.joinToString(" OR ")})"
                selectionArgs = scopeArgs + likeArgs.toTypedArray()
            } else {
                selection = scopeSelection
                selectionArgs = scopeArgs
            }

            val hits = mutableListOf<ThreadSearchHit>()
            var scanned = 0
            val maxScan = if (useSqlLike) limit * 4 else IN_THREAD_FULL_SCAN_CAP
            val cursor = contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC"
            )
            cursor?.use {
                val idIdx = it.getColumnIndexOrThrow(Telephony.Sms._ID)
                val addrIdx = it.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIdx = it.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIdx = it.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val typeIdx = it.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                val readIdx = it.getColumnIndexOrThrow(Telephony.Sms.READ)
                val subIdIdx = it.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                while (it.moveToNext() && hits.size <= limit && scanned < maxScan) {
                    scanned++
                    val addr = it.getString(addrIdx) ?: address
                    val body = it.getString(bodyIdx) ?: ""
                    if (IncomingSmsPolicy.isGhostConversation(addr, body)) continue
                    if (!SearchTextUtils.containsNormalized(body, trimmedQuery)) continue
                    val subId = if (subIdIdx >= 0 && !it.isNull(subIdIdx)) {
                        it.getInt(subIdIdx)
                    } else {
                        SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    }
                    hits.add(
                        ThreadSearchHit(
                            messageId = it.getLong(idIdx),
                            date = it.getLong(dateIdx),
                            body = body,
                            type = it.getInt(typeIdx),
                            read = it.getInt(readIdx) == 1,
                            subId = subId,
                            address = addr
                        )
                    )
                }
            }
            return hits to (scanned >= maxScan)
        }

        try {
            val (hits, hitScanLimit) = if (hasUnicodeOrSpacing) {
                queryThreadRows(useSqlLike = false, useEscape = false)
            } else {
                try {
                    queryThreadRows(useSqlLike = true, useEscape = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    queryThreadRows(useSqlLike = false, useEscape = false)
                }
            }

            val isCapped = hits.size > limit || hitScanLimit
            val trimmedHits = if (hits.size > limit) hits.take(limit) else hits
            val spamMetaMap = dbHelper.getSpamMetaMapForIds(trimmedHits.map { it.messageId })
            val isContact = !resolveContactName(address).isNullOrBlank()
            val cache = FilterRulesCache.getInstance(dbHelper)
            val preparedRules = cache.preparedRules()
            val senderPref = cache.senderPreference(address)

            val matches = trimmedHits.map { hit ->
                val meta = spamMetaMap[hit.messageId]
                val isSpam = if (meta != null) {
                    if (userPreferences.noSpamForContacts && isContact) false else meta.action == FilterAction.SPAM
                } else if (hit.type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                    SmsFilterEngine.evaluateMessage(
                        sender = hit.address,
                        body = hit.body,
                        prepared = preparedRules,
                        senderPreference = senderPref,
                        isContact = isContact,
                        noSpamForContacts = userPreferences.noSpamForContacts
                    ).action == FilterAction.SPAM
                } else {
                    false
                }
                ThreadSearchMatch(
                    messageId = hit.messageId,
                    date = hit.date,
                    body = hit.body,
                    type = hit.type,
                    isSpam = isSpam,
                    subId = hit.subId,
                    read = hit.read
                )
            }

            ThreadSearchResponse(matches = matches, isCapped = isCapped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error searching messages in thread $threadId", e)
            ThreadSearchResponse(emptyList(), isCapped = false)
        }
    }

    suspend fun searchContacts(query: String): List<ContactItem> = withContext(Dispatchers.IO) {
        val cleanQuery = PhoneNumberKeys.toLatinDigits(query).trim()
        val contacts = mutableListOf<ContactItem>()
        val seenKeys = mutableSetOf<String>()

        // 1. Get cached conversations to enrich matching contacts with threadId / snippet / photo
        val cachedThreads = try { getCachedThreads() } catch (_: Exception) { emptyList() }
        val threadsByCanonical = cachedThreads.associateBy { PhoneNumberKeys.canonical(it.address) }

        if (cleanQuery.isBlank()) {
            // Return top contacts alphabetically
            try {
                val cursor = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
                    ),
                    null,
                    null,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
                )
                cursor?.use {
                    val nameIdx = it.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = it.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    val photoIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                    while (it.moveToNext() && contacts.size < 50) {
                        val name = it.getString(nameIdx) ?: ""
                        val number = (it.getString(numIdx) ?: "").replace(" ", "")
                        val photoUri = if (photoIdx >= 0 && !it.isNull(photoIdx)) it.getString(photoIdx) else null
                        val key = PhoneNumberKeys.canonical(number)
                        if (number.isNotBlank() && seenKeys.add(key)) {
                            val thread = threadsByCanonical[key]
                            contacts.add(
                                ContactItem(
                                    name = name,
                                    number = number,
                                    photoUri = photoUri ?: thread?.photoUri,
                                    threadId = thread?.threadId,
                                    snippet = thread?.snippet
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error listing all contacts", e)
            }
            return@withContext contacts
        }

        // 2. Query ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI (Native phone matching)
        try {
            val filterUri = Uri.withAppendedPath(
                ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI,
                Uri.encode(cleanQuery)
            )
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
            )
            context.contentResolver.query(
                filterUri,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                while (cursor.moveToNext() && contacts.size < 50) {
                    val name = cursor.getString(nameIdx) ?: ""
                    val rawNumber = cursor.getString(numIdx) ?: ""
                    val number = rawNumber.replace(" ", "")
                    val photoUri = if (photoIdx >= 0 && !cursor.isNull(photoIdx)) cursor.getString(photoIdx) else null
                    val key = PhoneNumberKeys.canonical(number)
                    if (number.isNotBlank() && seenKeys.add(key)) {
                        val thread = threadsByCanonical[key]
                        contacts.add(
                            ContactItem(
                                name = name,
                                number = number,
                                photoUri = photoUri ?: thread?.photoUri,
                                threadId = thread?.threadId,
                                snippet = thread?.snippet
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Phone CONTENT_FILTER_URI query failed", e)
        }

        // 3. Fallback LIKE query on ContactsContract if filter returned empty or query has digits
        val digits = PhoneNumberKeys.digitsOnly(cleanQuery)
        if (contacts.isEmpty()) {
            val candidateKeys = if (digits.length >= 3) {
                (PhoneNumberKeys.keys(digits) + cleanQuery).distinct()
            } else {
                listOf(cleanQuery)
            }
            val selectionClauses = candidateKeys.joinToString(" OR ") {
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
            }
            val selectionArgs = candidateKeys.flatMap { listOf("%$it%", "%$it%") }.toTypedArray()

            try {
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
                    ),
                    selectionClauses,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                    while (cursor.moveToNext() && contacts.size < 50) {
                        val name = cursor.getString(nameIdx) ?: ""
                        val num = (cursor.getString(numIdx) ?: "").replace(" ", "")
                        val photoUri = if (photoIdx >= 0 && !cursor.isNull(photoIdx)) cursor.getString(photoIdx) else null
                        val key = PhoneNumberKeys.canonical(num)
                        if (num.isNotBlank() && seenKeys.add(key)) {
                            val thread = threadsByCanonical[key]
                            contacts.add(
                                ContactItem(
                                    name = name,
                                    number = num,
                                    photoUri = photoUri ?: thread?.photoUri,
                                    threadId = thread?.threadId,
                                    snippet = thread?.snippet
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Fallback contact search failed", e)
            }
        }

        // 4. Also search cached threads to find active conversations with unsaved numbers or matching snippets
        for (thread in cachedThreads) {
            val threadKey = PhoneNumberKeys.canonical(thread.address)
            if (threadKey in seenKeys) continue

            val matchesAddress = (digits.isNotBlank() && PhoneNumberKeys.keys(thread.address).any { it.contains(digits) }) ||
                thread.address.contains(cleanQuery, ignoreCase = true)
            val matchesName = thread.contactName?.contains(cleanQuery, ignoreCase = true) == true

            if (matchesAddress || matchesName) {
                seenKeys.add(threadKey)
                contacts.add(
                    ContactItem(
                        name = thread.contactName ?: thread.address,
                        number = thread.address,
                        photoUri = thread.photoUri,
                        threadId = thread.threadId,
                        snippet = thread.snippet
                    )
                )
            }
        }

        contacts
    }

    suspend fun getOrCreateThreadId(address: String): Long = withContext(Dispatchers.IO) {
        val sanitized = PhoneNumberKeys.sanitizeAddress(address)
        if (sanitized.isBlank()) return@withContext 0L

        // 1. Try system Telephony.Threads API
        try {
            val threadId = Telephony.Threads.getOrCreateThreadId(context, sanitized)
            if (threadId > 0L) return@withContext threadId
        } catch (e: Exception) {
            Log.w(TAG, "Telephony.Threads.getOrCreateThreadId failed for ${PhoneNumberKeys.redact(sanitized)}", e)
        }

        // 2. Fallback: Query Telephony.Sms directly for an existing thread with this address
        try {
            val candidateAddresses = (PhoneNumberKeys.keys(sanitized) + sanitized + address).filter { it.isNotBlank() }.distinct()
            val placeholders = candidateAddresses.joinToString(",") { "?" }
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.THREAD_ID),
                "${Telephony.Sms.ADDRESS} IN ($placeholders)",
                candidateAddresses.toTypedArray(),
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                val tIdIdx = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)
                if (tIdIdx >= 0 && cursor.moveToFirst()) {
                    val foundId = cursor.getLong(tIdIdx)
                    if (foundId > 0L) return@withContext foundId
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback thread ID lookup failed for ${PhoneNumberKeys.redact(sanitized)}", e)
        }

        0L
    }

    fun invalidateLookupCaches() {
        canonicalCache = null
        contactDetailCache = null
    }

    companion object {
        /** How long to wait for the radio-level sent acknowledgement before reporting failure. */
        private const val SEND_ACK_TIMEOUT_MS = 20_000L

        /** Maximum number of matching rows processed from search. */
        private const val SEARCH_RESULT_LIMIT = 250
        private const val FILTER_BROWSE_SCAN_LIMIT = 800
        private const val MAX_CONTACT_ADDRESS_CLAUSES = 25
        private const val IN_THREAD_SEARCH_LIMIT = 300
        private const val IN_THREAD_FULL_SCAN_CAP = 3000

        private val sendTokenCounter = AtomicLong(System.nanoTime())

        private fun uniqueRequestCode(): Int =
            (sendTokenCounter.incrementAndGet() and 0x7FFFFFFFL).toInt()
    }

    fun resolveContactDetail(phoneNumber: String): ContactDetail? {
        if (phoneNumber.isBlank()) return null
        PhoneNumberKeys.lookupValue(loadContactDetailMap(), phoneNumber)?.let { return it }
        try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            val projection = arrayOf(
                ContactsContract.PhoneLookup._ID,
                ContactsContract.PhoneLookup.LOOKUP_KEY,
                ContactsContract.PhoneLookup.DISPLAY_NAME,
                ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI,
                ContactsContract.PhoneLookup.PHOTO_URI
            )
            val cursor = context.contentResolver.query(uri, projection, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIdx = it.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                    val idIdx = it.getColumnIndex(ContactsContract.PhoneLookup._ID)
                    val keyIdx = it.getColumnIndex(ContactsContract.PhoneLookup.LOOKUP_KEY)
                    val thumbIdx = it.getColumnIndex(ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI)
                    val photoIdx = it.getColumnIndex(ContactsContract.PhoneLookup.PHOTO_URI)

                    val name = if (nameIdx >= 0) it.getString(nameIdx) else null
                    val contactId = if (idIdx >= 0 && !it.isNull(idIdx)) it.getLong(idIdx) else null
                    val lookupKey = if (keyIdx >= 0) it.getString(keyIdx) else null
                    val lookupUri = if (contactId != null && !lookupKey.isNullOrBlank()) {
                        ContactsContract.Contacts.getLookupUri(contactId, lookupKey)?.toString()
                    } else null

                    val photoUri = when {
                        thumbIdx >= 0 && !it.isNull(thumbIdx) -> it.getString(thumbIdx)
                        photoIdx >= 0 && !it.isNull(photoIdx) -> it.getString(photoIdx)
                        else -> null
                    }

                    if (!name.isNullOrBlank()) {
                        return ContactDetail(name, photoUri, lookupUri)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "PhoneLookup query failed", e)
        }
        return null
    }

    fun resolveContactName(phoneNumber: String): String? {
        return resolveContactDetail(phoneNumber)?.name
    }

    suspend fun getAllTabs(): List<SenderTab> = dbHelper.getAllTabs()

    suspend fun createTab(name: String, addresses: Collection<String> = emptyList()): Long =
        dbHelper.createTab(name, addresses)

    suspend fun updateTabName(tabId: Long, newName: String): Boolean =
        dbHelper.updateTabName(tabId, newName)

    suspend fun updateTabOrder(tabIds: List<Long>): Boolean =
        dbHelper.updateTabOrder(tabIds)

    suspend fun deleteTab(tabId: Long): Boolean =
        dbHelper.deleteTab(tabId)

    suspend fun addSendersToTab(tabId: Long, addresses: Collection<String>): Boolean =
        dbHelper.addSendersToTab(tabId, addresses)

    suspend fun removeSendersFromTab(tabId: Long, addresses: Collection<String>): Boolean =
        dbHelper.removeSendersFromTab(tabId, addresses)

    suspend fun setTabSenders(tabId: Long, addresses: Collection<String>): Boolean =
        dbHelper.setTabSenders(tabId, addresses)

    suspend fun getTabsForSender(address: String): List<SenderTab> =
        dbHelper.getTabsForSender(address)

    suspend fun setSenderTabs(address: String, tabIds: Collection<Long>) =
        dbHelper.setSenderTabs(address, tabIds)

    suspend fun getSenderPreference(address: String): SenderPreference? =
        dbHelper.getSenderPreference(address)

    suspend fun updateSenderPreferredSubId(address: String, preferredSubId: Int) =
        dbHelper.updateSenderPreferredSubId(address, preferredSubId)
}

data class SendSmsResult(
    val sent: Boolean,
    val storedInProvider: Boolean
) {
    companion object {
        val NOT_SENT = SendSmsResult(sent = false, storedInProvider = false)
    }
}

data class ContactDetail(
    val name: String,
    val photoUri: String? = null,
    val lookupUri: String? = null
)

data class ContactItem(
    val name: String,
    val number: String,
    val photoUri: String? = null,
    val threadId: Long? = null,
    val snippet: String? = null
)

private data class RawSmsRow(
    val id: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val date: Long,
    val type: Int,
    val read: Boolean,
    val status: Int,
    val subId: Int
)

private data class ThreadProviderRow(
    val threadId: Long,
    val date: Long,
    val messageCount: Int,
    val recipientIds: String,
    val snippet: String,
    val read: Boolean
)

private data class CachedLookupMap<T>(
    val loadedAt: Long,
    val values: Map<String, T>
)

private data class SearchHit(
    val messageId: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val date: Long,
    val read: Boolean,
    val type: Int,
    val subId: Int
)

data class MessageSearchResponse(
    val results: List<SearchMessageResult>,
    val isCapped: Boolean
)

internal fun isSearchResultCapped(
    resultCount: Int,
    limit: Int,
    hitScanLimit: Boolean
): Boolean = resultCount > limit || hitScanLimit

data class ThreadSearchResponse(
    val matches: List<ThreadSearchMatch>,
    val isCapped: Boolean
)

data class ThreadMessageWindow(
    val messages: List<SmsMessage>,
    val hasMoreOlder: Boolean,
    val hasMoreNewer: Boolean,
    val isContinuousWithLatest: Boolean
)

private data class ThreadSearchHit(
    val messageId: Long,
    val date: Long,
    val body: String,
    val type: Int,
    val read: Boolean,
    val subId: Int,
    val address: String
)

private const val LOOKUP_CACHE_TTL_MS = 60_000L
private const val SQLITE_IN_CHUNK_SIZE = 500

@Volatile
private var canonicalCache: CachedLookupMap<String>? = null

@Volatile
private var contactDetailCache: CachedLookupMap<ContactDetail>? = null

