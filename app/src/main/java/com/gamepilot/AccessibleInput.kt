package com.gamepilot

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/** Resolve the label again at dispatch against a fresh tree. The previously
 * observed coordinate must still be inside the unique eligible field or list. */
internal fun GameAccessibilityService.performInput(game: GameProfile, input: LiveInput.Accessible): Boolean {
    val root = rootInActiveWindow ?: return false
    val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
    queue.add(root)
    val metrics = resources.displayMetrics
    val x = (input.start.x * metrics.widthPixels).toInt()
    val y = (input.start.y * metrics.heightPixels).toInt()
    val bounds = Rect()
    var target: AccessibilityNodeInfo? = null
    var examined = 0
    val action = when (input.operation) {
        LiveInput.Operation.SCROLL_FORWARD -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        LiveInput.Operation.SCROLL_BACKWARD -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        LiveInput.Operation.TEXT -> AccessibilityNodeInfo.ACTION_SET_TEXT
        LiveInput.Operation.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
    }
    fun eligible(node: AccessibilityNodeInfo): Boolean {
        if (node.packageName?.toString() != game.packageName || node.isPassword ||
            !node.isEnabled || !node.isVisibleToUser) return false
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return false
        val label = listOf(node.text, node.contentDescription, node.hintText)
            .any { it != null && GameKnowledge.normalize(it.toString()) == input.label }
        if (!label || input.operation == LiveInput.Operation.BACK) return label
        if (node.actionList.none { it.id == action }) return false
        return when (input.operation) {
            LiveInput.Operation.TEXT -> node.isEditable && (node.text.isNullOrEmpty() || node.isShowingHintText) &&
                !node.isPassword && (node.maxTextLength <= 0 || node.maxTextLength >= input.value.length)
            else -> node.isScrollable
        }
    }
    try {
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            examined++
            try {
                if (node.packageName?.toString() != game.packageName || node.isPassword) continue
                if (eligible(node)) {
                    if (target != null) return false
                    target = node
                }
                if (node.childCount > 350 - examined - queue.size) return false
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
            } finally { if (node !== target) node.recycle() }
        }
        val fresh = target ?: return false
        if (!fresh.refresh() || !eligible(fresh)) return false
        return when (input.operation) {
            LiveInput.Operation.BACK -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            LiveInput.Operation.TEXT -> fresh.performAction(action, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, input.value)
            })
            else -> fresh.performAction(action)
        }
    } finally {
        target?.recycle()
        queue.forEach { it.recycle() }
    }
}
