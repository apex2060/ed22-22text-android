package org.ed22.text22

import android.content.Context

/**
 * Pushes the current unread inbox count to Little Explorer over [KioskLink.putUnread]
 * so the kiosk can draw its own banner (the status bar stays off). Never sends a message body.
 * Call off the main thread.
 */
object UnreadPush {
    fun push(ctx: Context) {
        try {
            val u = MessageStore.unread(ctx)
            val sender = u.latestAddress?.let { Contacts.name(ctx, it) }
            KioskLink.putUnread(ctx, u.count, sender)
        } catch (_: Exception) {
            // No kiosk, or the inbox could not be read: the last pushed count stays until the next try.
        }
    }
}
