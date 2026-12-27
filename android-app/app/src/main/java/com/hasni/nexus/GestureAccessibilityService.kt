package com.hasni.nexus

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

class GestureAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    private fun swipe(next: Boolean): Boolean {
        val width = resources.displayMetrics.widthPixels.toFloat()
        val height = resources.displayMetrics.heightPixels.toFloat()
        val x = width * 0.52f
        val path = Path().apply {
            if (next) {
                moveTo(x, height * 0.82f)
                lineTo(x, height * 0.23f)
            } else {
                moveTo(x, height * 0.23f)
                lineTo(x, height * 0.82f)
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile private var active: GestureAccessibilityService? = null

        fun swipeUp(): Boolean = active?.swipe(true) ?: false
        fun swipeDown(): Boolean = active?.swipe(false) ?: false

        fun isEnabled(context: Context): Boolean {
            val component = ComponentName(context, GestureAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { it.equals(component, ignoreCase = true) }
        }
    }
}
