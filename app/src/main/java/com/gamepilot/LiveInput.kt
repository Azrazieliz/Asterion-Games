package com.gamepilot

/** Coordinates are normalized to the current uninterrupted foreground observation.
 * These commands are transient. Only the semantic labels persist in routes. */
internal sealed interface LiveInput {
    val start: Point
    data class Point(val x: Float, val y: Float) {
        init { require(x >= 0f && x < 1f && y >= 0f && y < 1f) }
    }
    data class Contact(val from: Point, val to: Point, val duration: Long, val delay: Long = 0) {
        init { require(duration in 1..10000 && delay in 0..10000) }
    }
    data class Gesture(val contacts: List<Contact>) : LiveInput {
        init {
            require(contacts.isNotEmpty())
            require(contacts.map { it.from }.distinct().size == contacts.size)
        }
        override val start get() = contacts.first().from

        fun fits(maxFingers: Int, maxMillis: Long) =
            contacts.size <= maxFingers && contacts.all { it.duration + it.delay <= maxMillis }
    }
    enum class Operation { BACK, SCROLL_FORWARD, SCROLL_BACKWARD, TEXT }
    data class Accessible(override val start: Point, val operation: Operation, val label: String,
                          val value: String = "") : LiveInput {
        init {
            require(label.isNotBlank())
            if (operation == Operation.TEXT) require(safeText(value)) else require(value.isEmpty())
        }
    }

    companion object {
        // Never send key events, submit forms, append to user text or populate passwords.
        fun safeText(text: String) = text.isNotBlank() && text.length <= 160 &&
            text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

        fun from(action: GameAction): Gesture? = runCatching {
            val stroke = when (action) {
                is GameAction.Tap -> Point(action.x, action.y).let { Contact(it, it, action.duration) }
                is GameAction.Swipe -> Contact(Point(action.x1, action.y1), Point(action.x2, action.y2), action.duration)
                else -> return null
            }
            Gesture(listOf(stroke))
        }.getOrNull()
    }
}
