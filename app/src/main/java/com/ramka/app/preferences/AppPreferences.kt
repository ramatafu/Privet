package com.ramka.app.preferences

import android.content.Context
import com.ramka.app.background.BackgroundDeliveryPrefs
import com.ramka.app.discovery.MdnsPrefs

class AppPreferences(context: Context) : BackgroundDeliveryPrefs, MdnsPrefs {
    private val prefs = context.getSharedPreferences("ramka_app_prefs", Context.MODE_PRIVATE)

    var hasAskedNotificationPermission: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, value).apply()

    override var backgroundDeliveryEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_DELIVERY, true)
        set(value) = prefs.edit().putBoolean(KEY_BACKGROUND_DELIVERY, value).apply()

    override var persistentServiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_PERSISTENT_SERVICE, false)
        set(value) = prefs.edit().putBoolean(KEY_PERSISTENT_SERVICE, value).apply()

    override var backgroundHintShown: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_HINT_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_BACKGROUND_HINT_SHOWN, value).apply()

    override var mdnsEnabled: Boolean
        get() = prefs.getBoolean(KEY_MDNS, true)
        set(value) = prefs.edit().putBoolean(KEY_MDNS, value).apply()

    companion object {
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notification_permission"
        private const val KEY_BACKGROUND_DELIVERY = "background_delivery_enabled"
        private const val KEY_PERSISTENT_SERVICE = "persistent_service_enabled"
        private const val KEY_BACKGROUND_HINT_SHOWN = "background_hint_shown"
        private const val KEY_MDNS = "mdns_enabled"
    }
}