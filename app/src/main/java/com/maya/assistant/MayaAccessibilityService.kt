package com.maya.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

class MayaAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    suspend fun openApp(packageName: String): Boolean {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(launch)
            val opened = withTimeoutOrNull(10_000) {
                while (rootInActiveWindow?.packageName?.toString() != packageName) delay(250)
                true
            } ?: false
            if (opened) delay(1_500)
            opened
        } catch (_: Exception) {
            false
        }
    }

    suspend fun performClickByText(text: String, retries: Int = 6): Boolean {
        repeat(retries) {
            val root = rootInActiveWindow
            val found = root?.let { findMatchingNode(it, text) }
            val clicked = found?.let { node ->
                try {
                    var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
                    var result = false
                    while (current != null) {
                        if (current.isClickable) {
                            result = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            current.recycle()
                            break
                        }
                        val parent = current.parent
                        current.recycle()
                        current = parent
                    }
                    result
                } catch (_: Exception) { false }
            } ?: false
            found?.recycle()
            root?.recycle()
            if (clicked) return true
            delay(700)
        }
        return false
    }

    suspend fun typeTextInFocusedField(text: String, retries: Int = 6): Boolean {
        repeat(retries) {
            val root = rootInActiveWindow
            val field = root?.let { findEditable(it) }
            val success = try {
                field != null && run {
                    field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val args = android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
            } catch (_: Exception) { false }
            field?.recycle()
            root?.recycle()
            if (success) return true
            delay(700)
        }
        return false
    }

    private fun findMatchingNode(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        walkNodeTree(root, nodes)
        val needle = text.trim()
        val exact = nodes.firstOrNull {
            it.text?.toString()?.equals(needle, true) == true ||
                it.contentDescription?.toString()?.equals(needle, true) == true
        }
        val result = exact ?: nodes.firstOrNull {
            it.text?.toString()?.contains(needle, true) == true ||
                it.contentDescription?.toString()?.contains(needle, true) == true
        }
        nodes.filter { it !== result }.forEach { it.recycle() }
        return result
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        walkNodeTree(root, nodes)
        val result = nodes.firstOrNull { it.isFocused && it.isEditable }
            ?: nodes.firstOrNull { it.isEditable }
        nodes.filter { it !== result }.forEach { it.recycle() }
        return result
    }

    /** Returns owned node copies; every returned node must be recycled by the caller. */
    private fun walkNodeTree(node: AccessibilityNodeInfo, results: MutableList<AccessibilityNodeInfo>) {
        results += AccessibilityNodeInfo.obtain(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { walkNodeTree(child, results) } finally { child.recycle() }
        }
    }

    companion object {
        @Volatile
        var instance: MayaAccessibilityService? = null
            private set
    }
}
