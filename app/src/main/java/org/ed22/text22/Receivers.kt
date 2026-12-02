package org.ed22.text22

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.app.RemoteInput
import java.io.File
import org.ed22.text22.core.MessageRecord
import org.ed22.text22.core.MmsPdu
import org.ed22.text22.core.Phone

private fun BroadcastReceiver.async(ctx: Context, block: (Ed22TextApp) -> Unit) {
    val pending = goAsync()
    val app = ctx.applicationContext as Ed22TextApp
    app.io.execute { try { block(app) } finally { pending.finish() } }
}

private fun subIdOf(intent: Intent): Int =
    intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID))

/** Incoming SMS. Delivered only to the default SMS app. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return
        val subId = subIdOf(intent)
        async(ctx) { app ->
            msgs.groupBy { it.displayOriginatingAddress ?: it.originatingAddress ?: "" }.forEach { (address, parts) ->
                val body = parts.joinToString("") { it.displayMessageBody ?: it.messageBody ?: "" }
                val sentAt = parts.first().timestampMillis
                val uri = MessageStore.insertIncomingSms(ctx, address, body, sentAt, subId)
                val threadId = uri?.let { MessageStore.threadOf(ctx, it) }
                app.recorder.record(MessageRecord("in", "sms", address, emptyList(), body, sentAt, subId, threadId, "received", providerUri = uri?.toString()))
                if (threadId != null) Notifier.show(ctx, threadId, Contacts.name(ctx, address), body)
            }
            UnreadPush.push(ctx)
        }
    }
}

/** Incoming MMS notification (WAP push). The message itself is downloaded separately. */
class MmsWapPushReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val data = intent.getByteArrayExtra("data") ?: return
        val subId = subIdOf(intent)
        async(ctx) { app ->
            val pdu = try { MmsPdu.parse(data) } catch (e: Exception) {
                app.log.append("mms_parse_error", mapOf("error" to e.toString(), "bytes" to data.size)); return@async
            }
            when (pdu.messageType) {
                MmsPdu.NOTIFICATION_IND -> {
                    val loc = pdu.contentLocation ?: return@async
                    val tid = pdu.transactionId ?: loc
                    if (MessageStore.mmsExists(ctx, tid)) return@async
                    MmsDownloadWorker.enqueue(ctx, loc, tid, subId, 0)
                }
                MmsPdu.DELIVERY_IND -> app.log.append("message_status", mapOf("messageId" to pdu.messageId, "status" to "delivered", "to" to pdu.to.map(Phone::normalize)))
            }
        }
    }
}

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val uri = intent.getStringExtra("uri")?.let(Uri::parse) ?: return
        val part = intent.getIntExtra("part", 0); val parts = intent.getIntExtra("parts", 1)
        val code = resultCode
        val error = intent.getIntExtra("errorCode", 0)
        async(ctx) { app ->
            if (code != Activity.RESULT_OK) {
                MessageStore.setSmsType(ctx, uri, Telephony.Sms.MESSAGE_TYPE_FAILED)
                app.recorder.status(uri.toString(), "failed", mapOf("resultCode" to code, "errorCode" to error))
            } else if (part == parts - 1) {
                MessageStore.setSmsType(ctx, uri, Telephony.Sms.MESSAGE_TYPE_SENT)
                app.recorder.status(uri.toString(), "sent")
            }
        }
    }
}

class SmsDeliveredReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val uri = intent.getStringExtra("uri") ?: return
        if (resultCode == Activity.RESULT_OK) async(ctx) { app -> app.log.append("message_status", mapOf("providerUri" to uri, "status" to "delivered")) }
    }
}

class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val uri = intent.getStringExtra("uri")?.let(Uri::parse)
        intent.getStringExtra("file")?.let { File(it).delete() }
        val code = resultCode
        val response = intent.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA)
        async(ctx) { app ->
            val conf = response?.let { runCatching { MmsPdu.parse(it) }.getOrNull() }
            val ok = code == Activity.RESULT_OK && (conf == null || conf.responseStatus == null || conf.responseStatus == MmsPdu.RESPONSE_OK)
            uri?.let {
                MessageStore.setMmsBox(ctx, it, if (ok) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_FAILED, conf?.messageId)
                app.recorder.status(it.toString(), if (ok) "sent" else "failed", mapOf("resultCode" to code, "responseStatus" to conf?.responseStatus))
            }
        }
    }
}

/** Result of SmsManager.downloadMultimediaMessage: store, check attachments, record, notify. */
class MmsDownloadedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val file = File(intent.getStringExtra("file") ?: return)
        val loc = intent.getStringExtra("loc") ?: return
        val tid = intent.getStringExtra("tid") ?: loc
        val subId = intent.getIntExtra("subId", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val attempt = intent.getIntExtra("attempt", 0)
        val code = resultCode
        async(ctx) { app ->
            try {
                val bytes = if (code == Activity.RESULT_OK && file.exists()) file.readBytes() else null
                val pdu = bytes?.let { runCatching { MmsPdu.parse(it) }.getOrNull() }
                if (pdu == null || pdu.messageType != MmsPdu.RETRIEVE_CONF) {
                    if (attempt < 3) MmsDownloadWorker.enqueue(ctx, loc, tid, subId, attempt + 1)
                    else {
                        app.log.append("mms_download_failed", mapOf("resultCode" to code, "attempts" to attempt + 1))
                        Notifier.showSystem(ctx, ctx.getString(R.string.mms_download_failed))
                    }
                    return@async
                }
                if (MessageStore.mmsExists(ctx, tid)) return@async
                val self = Sender.selfNumber(ctx, subId)
                val p = pdu.copy(transactionId = tid)
                val uri = MessageStore.insertIncomingMms(ctx, p, subId, self)
                val media = p.parts.filter { !it.contentType.startsWith("text/") && it.contentType != "application/smil" }
                val infos = media.map { app.recorder.inspect(it.contentType, it.data, it.name, Recorder.Direction.IN) }
                val text = listOfNotNull(p.subject, p.parts.mapNotNull { it.text }.joinToString("\n").ifEmpty { null }).joinToString("\n").ifEmpty { null }
                val threadId = uri?.let { MessageStore.threadOf(ctx, it) }
                val others = (p.to + p.cc).map(Phone::normalize).filter { !MessageStore.samePhone(it, self) }
                app.recorder.record(MessageRecord("in", "mms", p.from, others, text, (p.dateSec ?: 0) * 1000, subId, threadId,
                    "received", infos, providerUri = uri?.toString(), subject = p.subject))
                if (threadId != null) {
                    val preview = when {
                        infos.any { it.action == "hidden" } -> ctx.getString(R.string.picture_hidden)
                        text != null -> text
                        else -> ctx.getString(R.string.picture_message)
                    }
                    Notifier.show(ctx, threadId, Contacts.name(ctx, p.from ?: ""), preview)
                }
                UnreadPush.push(ctx)
                // Tell the MMSC the message was retrieved.
                val ack = File(Sender.mmsDir(ctx), "ack-$tid.pdu").apply { writeBytes(MmsPdu.encodeNotifyRespInd(tid)) }
                runCatching { Sender.smsManager(ctx, subId).sendMultimediaMessage(ctx, Sender.mmsFileUri(ctx, ack), null, null, null) }
            } finally { file.delete() }
        }
    }
}

/** Reply from a notification. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val threadId = intent.getLongExtra("threadId", -1)
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.KEY_REPLY)?.toString() ?: return
        async(ctx) {
            val to = MessageStore.threadAddresses(ctx, threadId)
            Sender.sendText(ctx, to, text)
            MessageStore.markRead(ctx, threadId)
            Notifier.cancel(ctx, threadId)
        }
    }
}

class MarkReadReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val threadId = intent.getLongExtra("threadId", -1)
        async(ctx) { MessageStore.markRead(ctx, threadId); Notifier.cancel(ctx, threadId); UnreadPush.push(ctx) }
    }
}

/** "Respond via message" from the phone app when declining a call (required for the default SMS role). */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "android.intent.action.RESPOND_VIA_MESSAGE") {
            val to = intent.data?.schemeSpecificPart?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (to.isNotEmpty() && !text.isNullOrBlank()) {
                val app = applicationContext as Ed22TextApp
                app.io.execute { Sender.sendText(this, to, text); stopSelf(startId) }
                return START_NOT_STICKY
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

/** Keeps role status current after the device restarts. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        (ctx.applicationContext as Ed22TextApp).checkDefaultRole()
    }
}
