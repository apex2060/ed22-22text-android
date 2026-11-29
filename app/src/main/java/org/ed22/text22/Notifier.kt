package org.ed22.text22

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

object Notifier {
    const val CHANNEL = "messages"
    const val KEY_REPLY = "reply"

    private fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_HIGH))
    }

    private fun allowed(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            android.os.Build.VERSION.SDK_INT < 33

    fun show(ctx: Context, threadId: Long, title: String, text: String) {
        if (!allowed(ctx)) return
        ensureChannel(ctx)
        val id = threadId.toInt()
        val open = PendingIntent.getActivity(ctx, id, Intent(ctx, ThreadActivity::class.java).putExtra("threadId", threadId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val reply = PendingIntent.getBroadcast(ctx, id, Intent(ctx, ReplyReceiver::class.java).putExtra("threadId", threadId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE) // mutable: RemoteInput fills in the reply
        val read = PendingIntent.getBroadcast(ctx, id, Intent(ctx, MarkReadReceiver::class.java).putExtra("threadId", threadId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true).setContentIntent(open)
            .addAction(NotificationCompat.Action.Builder(0, ctx.getString(R.string.reply), reply)
                .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel(ctx.getString(R.string.reply)).build()).build())
            .addAction(0, ctx.getString(R.string.mark_read), read)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (e: SecurityException) { }
    }

    fun showSystem(ctx: Context, text: String) {
        if (!allowed(ctx)) return
        ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.app_name)).setContentText(text).setAutoCancel(true).build()
        try { NotificationManagerCompat.from(ctx).notify(text.hashCode(), n) } catch (e: SecurityException) { }
    }

    fun cancel(ctx: Context, threadId: Long) = NotificationManagerCompat.from(ctx).cancel(threadId.toInt())
}

object Contacts {
    private val cache = ConcurrentHashMap<String, String>()

    fun name(ctx: Context, address: String): String {
        if (address.isBlank()) return ctx.getString(R.string.unknown_sender)
        cache[address]?.let { return it }
        val name = try {
            ctx.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) { null } ?: address
        cache[address] = name
        return name
    }

    fun names(ctx: Context, addresses: List<String>) = addresses.joinToString(", ") { name(ctx, it) }
}
