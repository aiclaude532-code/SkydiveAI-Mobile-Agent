package com.skydive.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class ScreenSnapshot(
    val packageName: String,
    val elementsSummary: String,
    val nodeMap: Map<Int, AccessibilityNodeInfo>
)

class MobileAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MobileAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events are observed on-demand via rootInActiveWindow during agent steps.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
    }

    fun captureScreenSnapshot(): ScreenSnapshot {
        val root = rootInActiveWindow
            ?: return ScreenSnapshot("unknown", "(No active window available)", emptyMap())

        val pkg = root.packageName?.toString() ?: "unknown"
        val nodeMap = mutableMapOf<Int, AccessibilityNodeInfo>()
        val sb = StringBuilder()
        var nextId = 1

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val rect = Rect()
            node.getBoundsInScreen(rect)

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val isClickable = node.isClickable
            val isEditable = node.isEditable
            val isScrollable = node.isScrollable
            val isVisible = node.isVisibleToUser && rect.width() > 0 && rect.height() > 0

            if (isVisible && (isClickable || isEditable || isScrollable || text.isNotEmpty() || desc.isNotEmpty())) {
                val id = nextId++
                nodeMap[id] = node
                val cx = rect.centerX()
                val cy = rect.centerY()
                val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"

                sb.append("[$id] $cls")
                if (text.isNotEmpty()) sb.append(" text=\"${text.take(60)}\"")
                if (desc.isNotEmpty()) sb.append(" desc=\"${desc.take(60)}\"")
                if (isClickable) sb.append(" [clickable]")
                if (isEditable) sb.append(" [editable]")
                if (isScrollable) sb.append(" [scrollable]")
                sb.append(" center=($cx,$cy)\n")
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)
        val summary = if (sb.isEmpty()) "(Empty screen)" else sb.toString()
        return ScreenSnapshot(pkg, summary, nodeMap)
    }

    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return tapCoordinates(rect.centerX(), rect.centerY())
    }

    fun setTextOnNode(node: AccessibilityNodeInfo?, text: String): Boolean {
        val target = node ?: findFirstEditable(rootInActiveWindow) ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun tapCoordinates(x: Int, y: Int): Boolean {
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long = 350L): Boolean {
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun launchApp(packageOrName: String): Boolean {
        val pm = packageManager
        val directIntent = pm.getLaunchIntentForPackage(packageOrName)
        if (directIntent != null) {
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(directIntent)
            return true
        }

        // Fallback: match by app label
        val apps = pm.getInstalledApplications(0)
        val query = packageOrName.lowercase()
        val matched = apps.firstOrNull { app ->
            pm.getApplicationLabel(app).toString().lowercase().contains(query)
        } ?: return false

        val intent = pm.getLaunchIntentForPackage(matched.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true
    }
}
