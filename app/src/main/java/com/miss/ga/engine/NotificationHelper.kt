package com.miss.ga.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.net.toUri
import com.miss.ga.MainActivity
import com.miss.ga.R
import com.miss.ga.data.model.FilterAction
import com.miss.ga.data.util.AppPreferences
import com.miss.ga.data.util.UserPreferences
import com.miss.ga.receiver.NotificationActionReceiver
import com.miss.ga.receiver.NotificationActions
import com.miss.ga.receiver.ScheduledSmsReceiver

class NotificationHelper private constructor(
    private val context: Context,
    private val userPreferences: UserPreferences = AppPreferences(context)
) {

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val summaryStateLock = Any()
    private val trackedGroupItems = LinkedHashMap<Int, TrackedSummaryItem>()

    init {
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 1. Alert Channel (Normal)
            val alertChannel = NotificationChannel(
                CHANNEL_ALERT_ID,
                "SMS Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Standard notifications with sound and vibration for normal SMS"
                enableVibration(true)
                setShowBadge(true)
            }

            // 2. Silent Channel
            val silentChannel = NotificationChannel(
                CHANNEL_SILENT_ID,
                "Silent SMS Messages",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Silent incoming messages filtered without sound or vibration"
                enableVibration(false)
                setSound(null, null)
                setShowBadge(true)
            }

            notificationManager.createNotificationChannel(alertChannel)
            notificationManager.createNotificationChannel(silentChannel)
        }
    }

    fun showSmsNotification(
        threadId: Long,
        sender: String,
        contactName: String?,
        body: String,
        action: FilterAction,
        messageId: Long,
        timestamp: Long = System.currentTimeMillis(),
        subId: Int = android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID
    ) {
        // If action is SPAM, do NOT show any notification at all
        if (action == FilterAction.SPAM) {
            return
        }

        val channelId = if (action == FilterAction.NORMAL) CHANNEL_ALERT_ID else CHANNEL_SILENT_ID
        val unknownLabel = context.getString(R.string.unknown_sender)
        val displayName = IncomingSmsPolicy.displayName(contactName, sender, unknownLabel)
        val notificationId = notificationIdFor(threadId)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            setAction(Intent.ACTION_VIEW)
            data = buildActionUri("open", threadId, sender)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_THREAD_ID, threadId)
            putExtra(EXTRA_ADDRESS, sender)
            putExtra(EXTRA_CONTACT_NAME, contactName)
            putExtra(EXTRA_MESSAGE_ID, messageId)
            if (subId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                putExtra(EXTRA_SUB_ID, subId)
            }
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val userPerson = Person.Builder()
            .setName(context.getString(R.string.notification_user_me))
            .setKey("user_self")
            .build()

        val senderPerson = Person.Builder()
            .setName(displayName)
            .setKey(sender)
            .build()

        val existingStyle: NotificationCompat.MessagingStyle? = try {
            notificationManager.activeNotifications
                ?.find { it.id == notificationId }
                ?.notification
                ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to extract existing MessagingStyle", e)
            null
        }

        val baseStyle = existingStyle ?: run {
            val style = NotificationCompat.MessagingStyle(userPerson)
            style.setConversationTitle(null)
            style.setGroupConversation(false)

            val unreadList = getUnreadMessagesForThread(threadId)
            for ((msgBody, msgDate) in unreadList) {
                style.addMessage(msgBody, msgDate, senderPerson)
            }
            style
        }

        baseStyle.setConversationTitle(null)
        baseStyle.setGroupConversation(false)

        val alreadyAdded = baseStyle.messages.any { it.text?.toString() == body && it.timestamp == timestamp }
        if (!alreadyAdded) {
            baseStyle.addMessage(body, timestamp, senderPerson)
        }

        val finalStyle = if (baseStyle.messages.size > MAX_NOTIFICATION_MESSAGES) {
            val trimmedStyle = NotificationCompat.MessagingStyle(userPerson)
            trimmedStyle.setConversationTitle(null)
            trimmedStyle.setGroupConversation(false)
            for (msg in baseStyle.messages.takeLast(MAX_NOTIFICATION_MESSAGES)) {
                trimmedStyle.addMessage(msg)
            }
            trimmedStyle
        } else {
            baseStyle
        }

        val simRepo = com.miss.ga.data.telephony.SimRepository(context)
        val simInfo = if (subId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            simRepo.getSimInfo(subId)
        } else {
            null
        }

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setStyle(finalStyle)
            .setContentTitle(displayName)
            .setContentText(body)
            .setWhen(timestamp)
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setPriority(if (action == FilterAction.NORMAL) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)

        if (simInfo != null && simRepo.isDualSim()) {
            builder.setSubText(simInfo.badgeLabel)
        }

        buildActions(threadId, sender, messageId, body, subId).forEach { builder.addAction(it) }

        try {
            val notification = builder.build()
            synchronized(summaryStateLock) {
                NotificationManagerCompat.from(context).notify(notificationId, notification)
                syncSmsGroupSummaryLocked(
                    postedItem = GroupSummaryItem(
                        notificationId = notificationId,
                        title = displayName,
                        text = body,
                        timestamp = timestamp,
                        isAlert = channelId == CHANNEL_ALERT_ID
                    )
                )
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "POST_NOTIFICATIONS permission denied", e)
        }
    }

    fun showScheduledSmsFailureNotification(
        threadId: Long,
        address: String,
        body: String,
        scheduledId: Long,
        contactName: String?
    ) {
        val unknownLabel = context.getString(R.string.unknown_sender)
        val displayName = IncomingSmsPolicy.displayName(contactName, address, unknownLabel)
        val notificationId = scheduledFailureNotificationId(scheduledId)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_THREAD_ID, threadId)
            putExtra(EXTRA_ADDRESS, address)
            putExtra(EXTRA_CONTACT_NAME, contactName)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val retryIntent = Intent(context, ScheduledSmsReceiver::class.java).apply {
            action = ScheduledSmsReceiver.ACTION_RETRY_SCHEDULED_SMS
            putExtra(ScheduledSmsReceiver.EXTRA_SCHEDULED_ID, scheduledId)
        }
        val retryPendingIntent = PendingIntent.getBroadcast(
            context,
            retryRequestCode(scheduledId),
            retryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val retryAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_rotate,
            context.getString(R.string.retry),
            retryPendingIntent
        ).build()

        val cancelIntent = Intent(context, ScheduledSmsReceiver::class.java).apply {
            action = ScheduledSmsReceiver.ACTION_CANCEL_SCHEDULED_SMS
            putExtra(ScheduledSmsReceiver.EXTRA_SCHEDULED_ID, scheduledId)
        }
        val cancelPendingIntent = PendingIntent.getBroadcast(
            context,
            cancelRequestCode(scheduledId),
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            context.getString(R.string.notification_action_delete),
            cancelPendingIntent
        ).build()

        val title = context.getString(R.string.scheduled_sms_failed_title)
        val content = context.getString(R.string.scheduled_sms_failed_text, displayName)

        val builder = NotificationCompat.Builder(context, CHANNEL_ALERT_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText("$content\n\"$body\"")
            )
            .setContentIntent(contentPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .addAction(retryAction)
            .addAction(cancelAction)

        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "POST_NOTIFICATIONS permission denied", e)
        }
    }

    fun cancelScheduledSmsFailureNotification(scheduledId: Long) {
        notificationManager.cancel(scheduledFailureNotificationId(scheduledId))
    }

    private fun getUnreadMessagesForThread(threadId: Long): List<Pair<String, Long>> {
        val list = mutableListOf<Pair<String, Long>>()
        if (threadId <= 0) return list
        try {
            val projection = arrayOf(Telephony.Sms.BODY, Telephony.Sms.DATE)
            val selection = "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0"
            val selectionArgs = arrayOf(threadId.toString())
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} ASC"
            )?.use { cursor ->
                val bodyIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                while (cursor.moveToNext() && list.size < MAX_NOTIFICATION_MESSAGES) {
                    val msgBody = cursor.getString(bodyIdx) ?: continue
                    val msgDate = cursor.getLong(dateIdx)
                    list.add(msgBody to msgDate)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query unread messages for thread $threadId", e)
        }
        return list
    }

    private fun buildActions(
        threadId: Long,
        sender: String,
        messageId: Long,
        body: String,
        subId: Int = android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID
    ): List<NotificationCompat.Action> {
        fun actionIntent(action: String): Intent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                this.action = action
                this.data = buildActionUri(action, threadId, sender)
                putExtra(NotificationActions.EXTRA_THREAD_ID, threadId)
                putExtra(NotificationActions.EXTRA_ADDRESS, sender)
                putExtra(NotificationActions.EXTRA_MESSAGE_ID, messageId)
                if (subId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    putExtra(NotificationActions.EXTRA_SUB_ID, subId)
                }
            }

        val actions = mutableListOf<NotificationCompat.Action>()

        val otpCode = OtpExtractor.extractOtp(body)
        if (!otpCode.isNullOrBlank()) {
            val copyIntent = actionIntent(NotificationActions.ACTION_COPY_OTP).apply {
                putExtra(NotificationActions.EXTRA_OTP_CODE, otpCode)
            }
            val copyPendingIntent = PendingIntent.getBroadcast(
                context,
                copyOtpRequestCode(threadId),
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val copyAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_save,
                context.getString(R.string.notification_action_copy_otp, otpCode),
                copyPendingIntent
            )
                .setShowsUserInterface(false)
                .build()
            actions.add(copyAction)
        }

        // RemoteInput results are injected into the intent, so it must stay mutable.
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            replyRequestCode(threadId),
            actionIntent(NotificationActions.ACTION_REPLY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(NotificationActions.KEY_REPLY_TEXT)
            .setLabel(context.getString(R.string.notification_action_reply))
            .build()
        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            context.getString(R.string.notification_action_reply),
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()

        val markReadPendingIntent = PendingIntent.getBroadcast(
            context,
            markReadRequestCode(threadId),
            actionIntent(NotificationActions.ACTION_MARK_READ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val markReadAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_agenda,
            context.getString(R.string.notification_action_mark_read),
            markReadPendingIntent
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()

        actions.add(replyAction)
        actions.add(markReadAction)
        if (userPreferences.showNotificationDeleteAction) {
            val deletePendingIntent = PendingIntent.getBroadcast(
                context,
                deleteRequestCode(threadId),
                actionIntent(NotificationActions.ACTION_DELETE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val deleteAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_delete,
                context.getString(R.string.notification_action_delete),
                deletePendingIntent
            )
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_DELETE)
                .setShowsUserInterface(false)
                .build()
            actions.add(deleteAction)
        }

        return actions
    }

    private fun copyOtpRequestCode(threadId: Long): Int = (threadId xor (threadId ushr 32)).toInt() xor 0x43505900
    private fun replyRequestCode(threadId: Long): Int = (threadId xor (threadId ushr 32)).toInt()
    private fun markReadRequestCode(threadId: Long): Int = (threadId xor (threadId ushr 32)).toInt() xor 0x4D524400
    private fun deleteRequestCode(threadId: Long): Int = (threadId xor (threadId ushr 32)).toInt() xor 0x44454C00

    private fun scheduledFailureNotificationId(scheduledId: Long): Int = (scheduledId xor (scheduledId ushr 32)).toInt() xor 0x53464149
    private fun retryRequestCode(scheduledId: Long): Int = (scheduledId xor (scheduledId ushr 32)).toInt() xor 0x52545259
    private fun cancelRequestCode(scheduledId: Long): Int = (scheduledId xor (scheduledId ushr 32)).toInt() xor 0x43414E43

    fun cancelNotification(threadId: Long) {
        val notificationId = notificationIdFor(threadId)
        synchronized(summaryStateLock) {
            notificationManager.cancel(notificationId)
            syncSmsGroupSummaryLocked(excludedNotificationId = notificationId)
        }
    }

    private fun syncSmsGroupSummaryLocked(
        postedItem: GroupSummaryItem? = null,
        excludedNotificationId: Int? = null
    ) {
        val activeItems = try {
            notificationManager.activeNotifications
                ?.asSequence()
                ?.filter { sbn ->
                    sbn.id != GROUP_SUMMARY_NOTIFICATION_ID &&
                        sbn.id != excludedNotificationId &&
                        sbn.notification.group == GROUP_KEY_SMS &&
                        (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
                }
                ?.map { sbn ->
                    val extras = sbn.notification.extras
                    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                    val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                    val isAlert = sbn.notification.channelId != CHANNEL_SILENT_ID
                    GroupSummaryItem(
                        notificationId = sbn.id,
                        title = title,
                        text = text,
                        timestamp = sbn.notification.`when`,
                        isAlert = isAlert
                    )
                }
                ?.toList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to inspect active notifications for group summary", e)
            null
        }

        val now = System.currentTimeMillis()
        val mergedItems = mergeGroupSummaryItems(
            trackedItems = trackedGroupItems,
            systemActiveItems = activeItems,
            postedItem = postedItem,
            excludedNotificationId = excludedNotificationId,
            nowMillis = now
        )

        val summary = computeGroupSummary(mergedItems)
        if (summary == null) {
            notificationManager.cancel(GROUP_SUMMARY_NOTIFICATION_ID)
            return
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val summaryPendingIntent = PendingIntent.getActivity(
            context,
            GROUP_SUMMARY_NOTIFICATION_ID,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summaryText = "${summary.count} messages"
        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle(context.getString(R.string.app_name))
            .setSummaryText(summaryText)
        for (line in summary.lines) {
            inboxStyle.addLine(line)
        }

        val summaryChannelId = if (summary.hasAlertChild) CHANNEL_ALERT_ID else CHANNEL_SILENT_ID

        val summaryBuilder = NotificationCompat.Builder(context, summaryChannelId)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(summaryText)
            .setStyle(inboxStyle)
            .setGroup(GROUP_KEY_SMS)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(summaryPendingIntent)

        try {
            NotificationManagerCompat.from(context).notify(GROUP_SUMMARY_NOTIFICATION_ID, summaryBuilder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "POST_NOTIFICATIONS permission denied for summary", e)
        }
    }

    data class GroupSummaryItem(
        val notificationId: Int,
        val title: String,
        val text: String,
        val timestamp: Long,
        val isAlert: Boolean = true
    )

    internal data class TrackedSummaryItem(
        val item: GroupSummaryItem,
        val postedAtMillis: Long,
        var seenInSystem: Boolean
    )

    data class GroupSummaryModel(
        val count: Int,
        val lines: List<String>,
        val hasAlertChild: Boolean = true
    )

    companion object {
        const val CHANNEL_ALERT_ID = "misga_sms_alert_channel"
        const val CHANNEL_SILENT_ID = "misga_sms_silent_channel"
        const val GROUP_KEY_SMS = "com.miss.ga.SMS_GROUP"
        const val GROUP_SUMMARY_NOTIFICATION_ID = 0x4D534700
        const val EXTRA_THREAD_ID = "EXTRA_THREAD_ID"
        const val EXTRA_ADDRESS = "EXTRA_ADDRESS"
        const val EXTRA_CONTACT_NAME = "EXTRA_CONTACT_NAME"
        const val EXTRA_MESSAGE_ID = "EXTRA_MESSAGE_ID"
        const val EXTRA_SUB_ID = "EXTRA_SUB_ID"
        const val MAX_NOTIFICATION_MESSAGES = 25
        private const val MAX_SUMMARY_LINES = 5
        internal const val PENDING_SYNC_GRACE_MS = 2_000L

        private const val TAG = "NotificationHelper"

        @Volatile
        private var INSTANCE: NotificationHelper? = null

        fun getInstance(context: Context): NotificationHelper {
            val appContext = context.applicationContext ?: context
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: NotificationHelper(appContext).also { INSTANCE = it }
            }
        }

        internal fun notificationIdFor(threadId: Long): Int {
            val raw = (threadId xor (threadId ushr 32)).toInt()
            return if (raw == GROUP_SUMMARY_NOTIFICATION_ID) raw xor 1 else raw
        }

        internal fun actionUriString(action: String, threadId: Long, sender: String = ""): String {
            val encodedAction = java.net.URLEncoder.encode(action, "UTF-8")
            val base = "misga://notification_action/$encodedAction/$threadId"
            return if (threadId <= 0L && sender.isNotBlank()) {
                val encodedSender = java.net.URLEncoder.encode(sender, "UTF-8")
                "$base?sender=$encodedSender"
            } else {
                base
            }
        }

        internal fun buildActionUri(action: String, threadId: Long, sender: String = ""): Uri =
            actionUriString(action, threadId, sender).toUri()

        internal fun mergeGroupSummaryItems(
            trackedItems: MutableMap<Int, TrackedSummaryItem>,
            systemActiveItems: List<GroupSummaryItem>?,
            postedItem: GroupSummaryItem? = null,
            excludedNotificationId: Int? = null,
            nowMillis: Long = System.currentTimeMillis()
        ): List<GroupSummaryItem> {
            if (excludedNotificationId != null) {
                trackedItems.remove(excludedNotificationId)
            }

            if (systemActiveItems != null) {
                val activeById = systemActiveItems.associateBy { it.notificationId }
                val iterator = trackedItems.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    val id = entry.key
                    val tracked = entry.value
                    if (id == excludedNotificationId) {
                        iterator.remove()
                    } else if (id in activeById) {
                        entry.setValue(
                            TrackedSummaryItem(
                                item = activeById.getValue(id),
                                postedAtMillis = tracked.postedAtMillis,
                                seenInSystem = true
                            )
                        )
                    } else if (tracked.seenInSystem || nowMillis - tracked.postedAtMillis >= PENDING_SYNC_GRACE_MS) {
                        // Either dismissed by user after being visible, or grace period expired.
                        iterator.remove()
                    }
                }
                for (sysItem in systemActiveItems) {
                    if (sysItem.notificationId != excludedNotificationId && sysItem.notificationId !in trackedItems) {
                        trackedItems[sysItem.notificationId] = TrackedSummaryItem(
                            item = sysItem,
                            postedAtMillis = nowMillis,
                            seenInSystem = true
                        )
                    }
                }
            }

            if (postedItem != null && postedItem.notificationId != excludedNotificationId) {
                val alreadySeen = trackedItems[postedItem.notificationId]?.seenInSystem == true
                trackedItems[postedItem.notificationId] = TrackedSummaryItem(
                    item = postedItem,
                    postedAtMillis = nowMillis,
                    seenInSystem = alreadySeen
                )
            }

            return trackedItems.values.map { it.item }
        }

        internal fun computeGroupSummary(items: List<GroupSummaryItem>): GroupSummaryModel? {
            if (items.size < 2) return null
            val sorted = items.sortedByDescending { it.timestamp }
            val lines = sorted.take(MAX_SUMMARY_LINES).map { item ->
                when {
                    item.title.isNotBlank() && item.text.isNotBlank() -> "${item.title}: ${item.text}"
                    item.title.isNotBlank() -> item.title
                    else -> item.text
                }
            }
            return GroupSummaryModel(
                count = sorted.size,
                lines = lines,
                hasAlertChild = sorted.any { it.isAlert }
            )
        }
    }
}
