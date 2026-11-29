package org.ed22.text22

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.ed22.text22.core.AttachmentInfo
import org.ed22.text22.core.MessageRecord
import org.ed22.text22.core.MmsPdu
import org.ed22.text22.core.Phone

object Sender {
    private val reqCodes = AtomicInteger((System.currentTimeMillis() % 100_000).toInt())
    private val MMS_SERVICE_PACKAGES = listOf("com.android.mms.service", "com.android.phone")

    fun defaultSubId(): Int = SmsManager.getDefaultSmsSubscriptionId()

    @Suppress("DEPRECATION")
    fun smsManager(ctx: Context, subId: Int): SmsManager {
        val valid = subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val m = ctx.getSystemService(SmsManager::class.java)
            if (valid) m.createForSubscriptionId(subId) else m
        } else if (valid) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
    }

    /** This device's own number, used to keep it out of group-MMS thread recipients. */
    @Suppress("DEPRECATION")
    fun selfNumber(ctx: Context, subId: Int): String? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            ctx.getSystemService(SubscriptionManager::class.java).getPhoneNumber(subId).ifEmpty { null }
        else ctx.getSystemService(TelephonyManager::class.java).line1Number?.ifEmpty { null }
    } catch (e: SecurityException) { null }

    fun mmsFileUri(ctx: Context, file: File): Uri {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.mmsfiles", file)
        for (p in MMS_SERVICE_PACKAGES) try {
            ctx.grantUriPermission(p, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: Exception) { /* package not present on this device */ }
        return uri
    }

    fun mmsDir(ctx: Context) = File(ctx.cacheDir, "mms").apply { mkdirs() }

    private fun pending(ctx: Context, cls: Class<*>, fill: Intent.() -> Unit): PendingIntent =
        PendingIntent.getBroadcast(ctx, reqCodes.incrementAndGet(), Intent(ctx, cls).apply(fill),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE) // mutable: the system adds result extras

    /** Sends text to one or more recipients. Several recipients go as one group MMS. */
    fun sendText(ctx: Context, recipients: List<String>, text: String, subId: Int = defaultSubId()) {
        val to = recipients.map(Phone::normalize).filter { it.isNotEmpty() }.distinct()
        if (to.isEmpty() || text.isBlank()) return
        if (to.size > 1) { sendMms(ctx, to, text, emptyList(), subId); return }
        val app = ctx.applicationContext as Ed22TextApp
        val address = to.single()
        val threadId = MessageStore.threadId(ctx, to)
        val uri = MessageStore.insertOutgoingSms(ctx, address, text, subId, threadId)
        app.recorder.record(MessageRecord("out", "sms", null, to, text, System.currentTimeMillis(), subId, threadId, "queued", providerUri = uri?.toString()))
        val mgr = smsManager(ctx, subId)
        val parts = mgr.divideMessage(text)
        val sent = ArrayList<PendingIntent>(); val delivered = ArrayList<PendingIntent>()
        parts.indices.forEach { i ->
            sent += pending(ctx, SmsSentReceiver::class.java) { putExtra("uri", uri?.toString()); putExtra("part", i); putExtra("parts", parts.size) }
            delivered += pending(ctx, SmsDeliveredReceiver::class.java) { putExtra("uri", uri?.toString()) }
        }
        try {
            if (parts.size == 1) mgr.sendTextMessage(address, null, text, sent[0], delivered[0])
            else mgr.sendMultipartTextMessage(address, null, parts, sent, delivered)
        } catch (e: Exception) {
            uri?.let { MessageStore.setSmsType(ctx, it, Telephony.Sms.MESSAGE_TYPE_FAILED); app.recorder.status(it.toString(), "failed", mapOf("error" to e.toString())) }
        }
    }

    /**
     * Sends an MMS. Images are checked on-device first; an explicit image is not
     * sent (when block_explicit_outgoing is on) and the attempt is logged instead.
     * Returns false if the send was blocked.
     */
    fun sendMms(ctx: Context, recipients: List<String>, text: String?, images: List<Pair<String, ByteArray>>, subId: Int = defaultSubId()): Boolean {
        val app = ctx.applicationContext as Ed22TextApp
        val to = recipients.map(Phone::normalize).filter { it.isNotEmpty() }.distinct()
        if (to.isEmpty()) return false
        val threadId = MessageStore.threadId(ctx, to)

        val maxBytes = app.config.maxMmsBytesOverride.takeIf { it > 0 }
            ?: smsManager(ctx, subId).carrierConfigValues.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300 * 1024)
        val budget = ((maxBytes - 12_000) / images.size.coerceAtLeast(1)).coerceAtLeast(40_000)

        val parts = ArrayList<MmsPdu.Part>()
        val infos = ArrayList<AttachmentInfo>()
        text?.takeIf { it.isNotBlank() }?.let { parts += MmsPdu.Part("text/plain", it.toByteArray(), charset = 106) }
        images.forEachIndexed { i, (mime, raw) ->
            val (ct, data) = if (mime.startsWith("image/") && mime != "image/gif" && raw.size > budget) "image/jpeg" to compress(raw, budget) else mime to raw
            val info = app.recorder.inspect(ct, data, "image$i", Recorder.Direction.OUT)
            infos += info
            parts += MmsPdu.Part(ct, data, name = "image$i.${ct.substringAfter('/')}")
        }
        if (infos.any { it.action == "send_blocked" }) {
            app.recorder.record(MessageRecord("out", "mms", null, to, text, System.currentTimeMillis(), subId, threadId, "send_blocked", attachments = infos))
            return false
        }

        val tid = "T" + java.lang.Long.toHexString(System.currentTimeMillis()) + reqCodes.incrementAndGet()
        val uri = MessageStore.insertOutgoingMms(ctx, to, parts, subId, threadId, tid)
        app.recorder.record(MessageRecord("out", "mms", null, to, text, System.currentTimeMillis(), subId, threadId, "queued", attachments = infos, providerUri = uri?.toString()))
        val file = File(mmsDir(ctx), "send-$tid.pdu").apply { writeBytes(MmsPdu.encodeSendReq(tid, to, parts, dateSec = System.currentTimeMillis() / 1000)) }
        val pi = pending(ctx, MmsSentReceiver::class.java) { putExtra("uri", uri?.toString()); putExtra("file", file.absolutePath) }
        try {
            smsManager(ctx, subId).sendMultimediaMessage(ctx, mmsFileUri(ctx, file), null, null, pi)
        } catch (e: Exception) {
            file.delete()
            uri?.let { MessageStore.setMmsBox(ctx, it, Telephony.Mms.MESSAGE_BOX_FAILED); app.recorder.status(it.toString(), "failed", mapOf("error" to e.toString())) }
        }
        return true
    }

    /** Re-encodes an image as JPEG under the byte budget (carrier MMS limits are often 300 KB–1 MB). */
    fun compress(raw: ByteArray, budget: Int): ByteArray {
        var bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return raw
        var maxDim = 1600
        while (true) {
            val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height)
            val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
            for (q in intArrayOf(85, 70, 55, 40)) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (out.size() <= budget) { if (scaled !== bmp) scaled.recycle(); bmp.recycle(); return out.toByteArray() }
            }
            if (scaled !== bmp) scaled.recycle()
            maxDim = (maxDim * 0.7).toInt()
            if (maxDim < 240) { val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 30, out); bmp.recycle(); return out.toByteArray() }
        }
    }
}
