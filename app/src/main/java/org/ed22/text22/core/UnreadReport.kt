package org.ed22.text22.core

/** Pure unread summary for the kiosk banner: a count and the latest sender address (no body). */
object UnreadReport {
    data class Item(val date: Long, val address: String?)
    data class Unread(val count: Int, val latestAddress: String?)

    fun of(items: List<Item>): Unread {
        if (items.isEmpty()) return Unread(0, null)
        val latest = items.maxBy { it.date }
        return Unread(items.size, latest.address?.takeIf { it.isNotBlank() })
    }
}
