package com.phonedeck.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Performs input. Only ShareService calls it, and only for an approved viewer. */
class ControlService : AccessibilityService() {
    companion object { var instance: ControlService? = null }

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return false }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {} // nothing is read or stored
    override fun onInterrupt() {}

    /** Coordinates are fractions (0..1) of the screen. */
    @Suppress("DEPRECATION")
    fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        val size = Point()
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        fun px(f: Float, max: Int) = (f * max).coerceIn(0f, (max - 1).toFloat())
        val path = Path().apply {
            moveTo(px(x1, size.x), px(y1, size.y))
            if (x1 != x2 || y1 != y2) lineTo(px(x2, size.x), px(y2, size.y))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, ms)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun key(name: String) {
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return
        }
        performGlobalAction(action)
    }

    /** Inserts at the cursor. Password fields can't be read, so their contents are replaced. */
    fun type(text: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.isEditable) return false
        val old = if (node.isShowingHintText || node.isPassword) "" else node.text?.toString() ?: ""
        val a = node.textSelectionStart
        val b = node.textSelectionEnd
        val start = if (a in 0..old.length && b in 0..old.length) minOf(a, b) else old.length
        val end = if (a in 0..old.length && b in 0..old.length) maxOf(a, b) else old.length
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, old.replaceRange(start, end, text))
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val cursor = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursor)
        return true
    }
}
