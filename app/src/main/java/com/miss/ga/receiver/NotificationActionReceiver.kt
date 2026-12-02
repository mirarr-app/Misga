package com.miss.ga.receiver

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.RemoteInput
import com.miss.ga.R
import com.miss.ga.data.repository.SmsRepository
import com.miss.ga.engine.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Handles direct-reply and mark-as-read actions on message notifications.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val hasThreadIdExtra = intent.hasExtra(NotificationActions.EXTRA_THREAD_ID)
        val threadId = intent.getLongExtra(NotificationActions.EXTRA_THREAD_ID, -1L)
        if (threadId <= 0 && action != NotificationActions.ACTION_REPLY) return

        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = try {
            powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "misga:NotifActionWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire WakeLock", e)
            null
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                val repository = SmsRepository(appContext)
                when (action) {
                    NotificationActions.ACTION_COPY_OTP -> {
                        val otpCode = intent.getStringExtra(NotificationActions.EXTRA_OTP_CODE).orEmpty()
                        if (otpCode.isNotBlank()) {
                            withContext(Dispatchers.Main) {
                                val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("OTP Code", otpCode))
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.otp_copied_to_clipboard, otpCode),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    NotificationActions.ACTION_REPLY -> {
                        val replyBody = extractReplyText(intent)
                        if (replyBody == null) {
                            Log.w(TAG, "Direct reply ignored: missing or blank reply body")
                            return@launch
                        }
                        var address = intent.getStringExtra(NotificationActions.EXTRA_ADDRESS).orEmpty().trim()
                        if (address.isBlank() && threadId > 0) {
                            address = repository.getAddressForThread(threadId).trim()
                        }
                        if (address.isBlank()) {
                            Log.w(TAG, "Direct reply failed: missing address for thread $threadId")
                            if (hasThreadIdExtra) {
                                NotificationActions.cancel(appContext, threadId)
                            }
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.send_failed_check_signal),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            return@launch
                        }
                        val subIdFromIntent = intent.getIntExtra(
                            NotificationActions.EXTRA_SUB_ID,
                            SubscriptionManager.INVALID_SUBSCRIPTION_ID
                        ).takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID && it >= 0 }
                        val resolvedThreadId = if (threadId > 0) {
                            threadId
                        } else {
                            repository.getOrCreateThreadId(address)
                        }
                        val result = repository.sendSms(
                            address = address,
                            body = replyBody,
                            threadId = resolvedThreadId,
                            fallbackSubId = subIdFromIntent,
                            waitForAck = false
                        )
                        if (result.sent) {
                            if (resolvedThreadId > 0) {
                                repository.markThreadRead(resolvedThreadId, address)
                            }
                            if (hasThreadIdExtra) {
                                NotificationActions.cancel(appContext, threadId)
                            }
                            if (resolvedThreadId > 0 && resolvedThreadId != threadId) {
                                NotificationActions.cancel(appContext, resolvedThreadId)
                            }
                        } else {
                            if (hasThreadIdExtra) {
                                NotificationActions.cancel(appContext, threadId)
                            }
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.send_failed_check_signal),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        return@launch
                    }
                    NotificationActions.ACTION_MARK_READ -> Unit
                    NotificationActions.ACTION_DELETE -> {
                        val messageId = intent.getLongExtra(NotificationActions.EXTRA_MESSAGE_ID, -1L)
                        if (messageId > 0) {
                            repository.deleteMessage(messageId)
                        } else if (threadId > 0) {
                            repository.deleteThread(threadId)
                        }
                        if (threadId > 0) {
                            NotificationActions.cancel(appContext, threadId)
                        }
                        return@launch
                    }
                    else -> return@launch
                }
                if (threadId > 0) {
                    val actionAddress = intent.getStringExtra(NotificationActions.EXTRA_ADDRESS).orEmpty().trim()
                    repository.markThreadRead(threadId, actionAddress)
                    NotificationActions.cancel(appContext, threadId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Notification action failed", e)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing WakeLock", e)
                }
                pendingResult.finish()
                scope.cancel()
            }
        }
    }

    private fun extractReplyText(intent: Intent): String? {
        val bundle = RemoteInput.getResultsFromIntent(intent)
            ?: android.app.RemoteInput.getResultsFromIntent(intent)
        val directFallback = intent.getCharSequenceExtra(NotificationActions.KEY_REPLY_TEXT)
            ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        return extractReplyTextFromBundle(bundle, directFallback)
    }

    companion object {
        private const val TAG = "NotifActionReceiver"
        private const val WAKE_LOCK_TIMEOUT_MS = 15_000L
        private val SUPPORTED_ACTIONS = setOf(
            NotificationActions.ACTION_COPY_OTP,
            NotificationActions.ACTION_REPLY,
            NotificationActions.ACTION_MARK_READ,
            NotificationActions.ACTION_DELETE
        )

        internal fun extractReplyTextFromBundle(
            bundle: Bundle?,
            fallbackText: CharSequence? = null
        ): String? {
            if (bundle == null) {
                return extractReplyTextFromEntries(emptyMap(), fallbackText)
            }
            val entries = linkedMapOf<String, CharSequence?>()
            for (key in bundle.keySet()) {
                entries[key] = bundle.getCharSequence(key)
            }
            return extractReplyTextFromEntries(entries, fallbackText)
        }

        internal fun extractReplyTextFromEntries(
            entries: Map<String, CharSequence?>,
            fallbackText: CharSequence? = null
        ): String? {
            val priorityKeys = listOf(
                NotificationActions.KEY_REPLY_TEXT,
                Intent.EXTRA_TEXT,
                "android.intent.extra.TEXT"
            )
            for (key in priorityKeys) {
                entries[key]
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
            }
            for ((_, value) in entries) {
                value
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
            }
            return fallbackText
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    }
}

/** Holds action constants plus helpers shared with [com.miss.ga.engine.NotificationHelper]. */
object NotificationActions {
    const val ACTION_COPY_OTP = "com.miss.ga.ACTION_NOTIFICATION_COPY_OTP"
    const val EXTRA_OTP_CODE = "EXTRA_OTP_CODE"
    const val ACTION_REPLY = "com.miss.ga.ACTION_NOTIFICATION_REPLY"
    const val ACTION_MARK_READ = "com.miss.ga.ACTION_NOTIFICATION_MARK_READ"
    const val ACTION_DELETE = "com.miss.ga.ACTION_NOTIFICATION_DELETE"
    const val KEY_REPLY_TEXT = "com.miss.ga.KEY_NOTIFICATION_REPLY_TEXT"
    const val EXTRA_THREAD_ID = "EXTRA_THREAD_ID"
    const val EXTRA_ADDRESS = "EXTRA_ADDRESS"
    const val EXTRA_MESSAGE_ID = "EXTRA_MESSAGE_ID"
    const val EXTRA_SUB_ID = "EXTRA_SUB_ID"

    fun cancel(context: Context, threadId: Long) {
        NotificationHelper.getInstance(context.applicationContext ?: context).cancelNotification(threadId)
    }
}
