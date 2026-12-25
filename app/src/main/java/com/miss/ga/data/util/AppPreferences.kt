package com.miss.ga.data.util

import android.content.Context
import android.content.SharedPreferences

interface UserPreferences {
    var showContactsOnly: Boolean
    var showShamsiDate: Boolean
    var enableDateTapShamsiToggle: Boolean
    var showNotificationDeleteAction: Boolean
    var showTabs: Boolean
    var showSimFilter: Boolean
    var noSpamForContacts: Boolean
    var undoSendEnabled: Boolean
    var undoSendDelaySeconds: Int
    var enableSwipeGestures: Boolean
        get() = true
        set(_) {}
    var recentSearches: List<String>
        get() = emptyList()
        set(_) {}
}

class AppPreferences(
    private val prefs: SharedPreferences
) : UserPreferences {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    override var showContactsOnly: Boolean
        get() = prefs.getBoolean(KEY_SHOW_CONTACTS_ONLY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_CONTACTS_ONLY, value).apply()
        }

    override var showShamsiDate: Boolean
        get() = prefs.getBoolean(KEY_SHOW_SHAMSI_DATE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_SHAMSI_DATE, value).apply()
        }

    override var enableDateTapShamsiToggle: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_DATE_TAP_SHAMSI_TOGGLE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_DATE_TAP_SHAMSI_TOGGLE, value).apply()
        }

    override var showNotificationDeleteAction: Boolean
        get() = prefs.getBoolean(KEY_SHOW_NOTIFICATION_DELETE_ACTION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_NOTIFICATION_DELETE_ACTION, value).apply()
        }

    override var showTabs: Boolean
        get() = prefs.getBoolean(KEY_SHOW_TABS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_TABS, value).apply()
        }

    override var showSimFilter: Boolean
        get() = prefs.getBoolean(KEY_SHOW_SIM_FILTER, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SHOW_SIM_FILTER, value).apply()
        }

    override var noSpamForContacts: Boolean
        get() = prefs.getBoolean(KEY_NO_SPAM_FOR_CONTACTS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_NO_SPAM_FOR_CONTACTS, value).apply()
        }

    override var undoSendEnabled: Boolean
        get() = prefs.getBoolean(KEY_UNDO_SEND_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_UNDO_SEND_ENABLED, value).apply()
        }

    override var undoSendDelaySeconds: Int
        get() = prefs.getInt(KEY_UNDO_SEND_DELAY_SECONDS, 4).coerceIn(3, 5)
        set(value) {
            prefs.edit().putInt(KEY_UNDO_SEND_DELAY_SECONDS, value.coerceIn(3, 5)).apply()
        }

    override var enableSwipeGestures: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_SWIPE_GESTURES, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLE_SWIPE_GESTURES, value).apply()
        }

    var hasRequestedStartupPermissions: Boolean
        get() = prefs.getBoolean(KEY_HAS_REQUESTED_STARTUP_PERMISSIONS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_HAS_REQUESTED_STARTUP_PERMISSIONS, value).apply()
        }

    override var recentSearches: List<String>
        get() = SearchTextUtils.deserializeRecentSearches(prefs.getString(KEY_RECENT_SEARCHES, null))
        set(value) {
            prefs.edit().putString(KEY_RECENT_SEARCHES, SearchTextUtils.serializeRecentSearches(value)).apply()
        }

    companion object {
        const val PREFS_NAME = "misga_preferences"
        const val KEY_SHOW_CONTACTS_ONLY = "show_contacts_only"
        const val KEY_SHOW_SHAMSI_DATE = "show_shamsi_date"
        const val KEY_ENABLE_DATE_TAP_SHAMSI_TOGGLE = "enable_date_tap_shamsi_toggle"
        const val KEY_SHOW_NOTIFICATION_DELETE_ACTION = "show_notification_delete_action"
        const val KEY_SHOW_TABS = "show_tabs"
        const val KEY_SHOW_SIM_FILTER = "show_sim_filter"
        const val KEY_NO_SPAM_FOR_CONTACTS = "no_spam_for_contacts"
        const val KEY_UNDO_SEND_ENABLED = "undo_send_enabled"
        const val KEY_UNDO_SEND_DELAY_SECONDS = "undo_send_delay_seconds"
        const val KEY_ENABLE_SWIPE_GESTURES = "enable_swipe_gestures"
        const val KEY_HAS_REQUESTED_STARTUP_PERMISSIONS = "has_requested_startup_permissions"
        const val KEY_RECENT_SEARCHES = "recent_searches"
    }
}
