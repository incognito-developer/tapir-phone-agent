package app.tapir.agent.direct

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import app.tapir.agent.direct.internal.Engine

/**
 * The accessibility service. Thin: all behaviour is in the engine, which keeps it idle (no event
 * types, no reads, no actions) unless app code has opened a session. Enabled only by the user in
 * Settings; the module never enables it.
 */
class DirectAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        Engine.onServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) = Engine.onAccessibilityEvent(this, event)

    override fun onInterrupt() = Engine.onInterrupt()

    override fun onUnbind(intent: Intent?): Boolean {
        Engine.onServiceGone(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Engine.onServiceGone(this)
        super.onDestroy()
    }
}
