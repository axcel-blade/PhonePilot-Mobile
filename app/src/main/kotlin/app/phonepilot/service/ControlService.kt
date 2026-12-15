package app.phonepilot.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.view.accessibility.AccessibilityEvent
import app.phonepilot.PhonePilot

/** Lets the app read the screen and make gestures. It ignores events: it only acts on requests. */
class ControlService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
        PhonePilot.refreshAccess()
        // Android starts this again after an update or a crash, and some phones do not announce updates.
        ConnectionService.startFromBackground(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        PhonePilot.refreshAccess()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    companion object {
        /** Set only while the owner has the service turned on. */
        @Volatile var instance: ControlService? = null
            private set
    }
}

/** Lets the app list current notifications when asked. Nothing is stored. */
class NotificationAccess : NotificationListenerService() {
    override fun onListenerConnected() {
        instance = this
        PhonePilot.refreshAccess()
        ConnectionService.startFromBackground(this) // also after an update, like ControlService
    }

    override fun onListenerDisconnected() {
        instance = null
        PhonePilot.refreshAccess()
    }

    companion object {
        @Volatile var instance: NotificationAccess? = null
            private set
    }
}
