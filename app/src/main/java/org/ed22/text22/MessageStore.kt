package org.ed22.text22

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import android.telephony.SubscriptionManager
import org.ed22.text22.core.MmsPdu
import org.ed22.text22.core.Phone
import org.ed22.text22.core.UnreadReport

/**
 * Reads and writes the system SMS/MMS store (Telephony provider). Only the
 * default SMS app may write to it, which is why 22Text must hold that role.
 */
object MessageStore {
    private val MMS_PART = Uri.parse("content://mms/part")
    private const val ADDR_FROM = 137
    private const val ADDR_TO = 151
    private const val ADDR_CC = 130

    data class Thread(val id: Long, val date: Long, val snippet: String, val read: Boolean, val addresses: List<String>)
    data class Attachment(val partUri: Uri, val contentType: String, val name: String?)
    data class Message(
        val key: String, val uri: Uri, val outgoing: Boolean, val address: String?, val body: String?,
        val date: Long, val status: String, val attachments: List<Attachment>,
    )

    // ---------------- threads ----------------

    fun threadId(ctx: Context, addresses: Collection<String>): Long =
        Telephony.Threads.getOrCreateThreadId(ctx, addresses.map { Phone.normalize(it) }.toSet())

    fun threads(ctx: Context): List<Thread> {
        val canon = HashMap<Long, String>()
        ctx.contentResolver.query(Uri.parse("content://mms-sms/canonical-addresses"), arrayOf("_id", "address"), null, null, null)?.use { c ->
            while (c.moveToNext()) canon[c.getLong(0)] = c.getString(1)
        }
        val out = ArrayList<Thread>()
        val uri = Telephony.Threads.CONTENT_URI.buildUpon().appendQueryParameter("simple", "true").build()
        ctx.contentResolver.query(uri, arrayOf("_id", "date", "snippet", "read", "recipient_ids", "message_count"), "message_count > 0", null, "date DESC")?.use { c ->
            while (c.moveToNext()) {
                val ids = (c.getString(4) ?: "").split(' ').mapNotNull { it.toLongOrNull() }
                out += Thread(c.getLong(0), c.getLong(1), c.getString(2) ?: "", c.getInt(3) == 1, ids.mapNotNull { canon[it] })
            }
        }
        return out
    }

    fun threadAddresses(ctx: Context, threadId: Long): List<String> = threads(ctx).firstOrNull { it.id == threadId }?.addresses ?: emptyList()

    /** Unread inbox SMS + MMS: count and the most recent sender address (no body). */
    fun unread(ctx: Context): UnreadReport.Unread {
        val items = ArrayList<UnreadReport.Item>()
        ctx.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI, arrayOf("date", "address"), "read = 0", null, null,
        )?.use { c ->
            while (c.moveToNext()) items += UnreadReport.Item(c.getLong(0), c.getString(1))
        }
        ctx.contentResolver.query(
            Telephony.Mms.Inbox.CONTENT_URI, arrayOf("_id", "date"), "read = 0", null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                items += UnreadReport.Item(c.getLong(1) * 1000, mmsSender(ctx, id))
            }
        }
        return UnreadReport.of(items)
    }

    fun messages(ctx: Context, threadId: Long): List<Message> {
        val out = ArrayList<Message>()
        val cr = ctx.contentResolver
        cr.query(Telephony.Sms.CONTENT_URI, arrayOf("_id", "address", "body", "date", "type"), "thread_id = ?", arrayOf("$threadId"), null)?.use { c ->
            while (c.moveToNext()) {
                val type = c.getInt(4)
                val status = when (type) { Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"; Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> "sending"; else -> "" }
                out += Message("s${c.getLong(0)}", Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, "${c.getLong(0)}"),
                    type != Telephony.Sms.MESSAGE_TYPE_INBOX, c.getString(1), c.getString(2), c.getLong(3), status, emptyList())
            }
        }
        cr.query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "date", "msg_box", "sub"), "thread_id = ? AND m_type IN (128, 132)", arrayOf("$threadId"), null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val box = c.getInt(2)
                var text: String? = null
                val atts = ArrayList<Attachment>()
                cr.query(MMS_PART, arrayOf("_id", "ct", "text", "name", "cl"), "mid = ?", arrayOf("$id"), null)?.use { p ->
                    while (p.moveToNext()) {
                        val ct = p.getString(1) ?: continue
                        when {
                            ct == "application/smil" -> {}
                            ct == "text/plain" -> text = listOfNotNull(text, p.getString(2)).joinToString("\n")
                            else -> atts += Attachment(Uri.withAppendedPath(MMS_PART, "${p.getLong(0)}"), ct, p.getString(3) ?: p.getString(4))
                        }
                    }
                }
                val status = when (box) { Telephony.Mms.MESSAGE_BOX_FAILED -> "failed"; Telephony.Mms.MESSAGE_BOX_OUTBOX -> "sending"; else -> "" }
                out += Message("m$id", Uri.withAppendedPath(Telephony.Mms.CONTENT_URI, "$id"), box != Telephony.Mms.MESSAGE_BOX_INBOX,
                    if (box == Telephony.Mms.MESSAGE_BOX_INBOX) mmsSender(ctx, id) else null,
                    listOfNotNull(c.getString(3)?.takeIf { it.isNotBlank() }, text).joinToString("\n").ifEmpty { null },
                    c.getLong(1) * 1000, status, atts)
            }
        }
        return out.sortedBy { it.date }
    }

    private fun mmsSender(ctx: Context, id: Long): String? =
        ctx.contentResolver.query(Uri.parse("content://mms/$id/addr"), arrayOf("address"), "type = $ADDR_FROM", null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    fun markRead(ctx: Context, threadId: Long) {
        val v = ContentValues().apply { put("read", 1); put("seen", 1) }
        ctx.contentResolver.update(Telephony.Sms.CONTENT_URI, v, "thread_id = ? AND read = 0", arrayOf("$threadId"))
        ctx.contentResolver.update(Telephony.Mms.CONTENT_URI, v, "thread_id = ? AND read = 0", arrayOf("$threadId"))
    }

    fun readPart(ctx: Context, uri: Uri): ByteArray? = try { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (e: Exception) { null }

    // ---------------- SMS ----------------

    fun insertIncomingSms(ctx: Context, address: String, body: String, sentAt: Long, subId: Int): Uri? =
        ctx.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address); put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis()); put(Telephony.Sms.DATE_SENT, sentAt)
            put(Telephony.Sms.READ, 0); put(Telephony.Sms.SEEN, 0)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) put(Telephony.Sms.SUBSCRIPTION_ID, subId)
        })

    fun insertOutgoingSms(ctx: Context, address: String, body: String, subId: Int, threadId: Long): Uri? =
        ctx.contentResolver.insert(Telephony.Sms.Outbox.CONTENT_URI, ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address); put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis()); put(Telephony.Sms.READ, 1); put(Telephony.Sms.SEEN, 1)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX); put(Telephony.Sms.THREAD_ID, threadId)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) put(Telephony.Sms.SUBSCRIPTION_ID, subId)
        })

    fun setSmsType(ctx: Context, uri: Uri, type: Int) {
        ctx.contentResolver.update(uri, ContentValues().apply { put(Telephony.Sms.TYPE, type) }, null, null)
    }

    fun threadOf(ctx: Context, uri: Uri): Long? =
        ctx.contentResolver.query(uri, arrayOf("thread_id"), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    // ---------------- MMS ----------------

    /** Stores a downloaded m-retrieve-conf. Returns the new message URI. */
    fun insertIncomingMms(ctx: Context, pdu: MmsPdu.Pdu, subId: Int, self: String?): Uri? {
        val others = (listOfNotNull(pdu.from) + pdu.to + pdu.cc).map(Phone::normalize).filter { it.isNotEmpty() && !samePhone(it, self) }.toSet()
        val threadId = threadId(ctx, others.ifEmpty { setOf(pdu.from ?: "unknown") })
        val textOnly = pdu.parts.all { it.contentType.startsWith("text/") || it.contentType == "application/smil" }
        val uri = ctx.contentResolver.insert(Telephony.Mms.Inbox.CONTENT_URI, ContentValues().apply {
            put("thread_id", threadId); put("date", System.currentTimeMillis() / 1000); put("date_sent", pdu.dateSec ?: 0)
            put("msg_box", Telephony.Mms.MESSAGE_BOX_INBOX); put("read", 0); put("seen", 0)
            put("m_type", MmsPdu.RETRIEVE_CONF); put("v", 0x12); put("ct_t", pdu.contentType ?: "application/vnd.wap.multipart.related")
            pdu.subject?.let { put("sub", it); put("sub_cs", 106) }
            pdu.messageId?.let { put("m_id", it) }; pdu.transactionId?.let { put("tr_id", it) }
            put("text_only", if (textOnly) 1 else 0)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) put("sub_id", subId)
        }) ?: return null
        val id = uri.lastPathSegment!!
        writeParts(ctx, id, pdu.parts)
        writeAddr(ctx, id, pdu.from ?: "", ADDR_FROM)
        pdu.to.forEach { writeAddr(ctx, id, it, ADDR_TO) }
        pdu.cc.forEach { writeAddr(ctx, id, it, ADDR_CC) }
        return uri
    }

    fun insertOutgoingMms(ctx: Context, to: List<String>, parts: List<MmsPdu.Part>, subId: Int, threadId: Long, tid: String): Uri? {
        val uri = ctx.contentResolver.insert(Telephony.Mms.Outbox.CONTENT_URI, ContentValues().apply {
            put("thread_id", threadId); put("date", System.currentTimeMillis() / 1000)
            put("msg_box", Telephony.Mms.MESSAGE_BOX_OUTBOX); put("read", 1); put("seen", 1)
            put("m_type", MmsPdu.SEND_REQ); put("v", 0x12); put("ct_t", "application/vnd.wap.multipart.related")
            put("tr_id", tid); put("text_only", if (parts.all { it.contentType.startsWith("text/") }) 1 else 0)
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) put("sub_id", subId)
        }) ?: return null
        val id = uri.lastPathSegment!!
        writeParts(ctx, id, parts)
        writeAddr(ctx, id, "insert-address-token", ADDR_FROM)
        to.forEach { writeAddr(ctx, id, it, ADDR_TO) }
        return uri
    }

    fun setMmsBox(ctx: Context, uri: Uri, box: Int, messageId: String? = null) {
        ctx.contentResolver.update(uri, ContentValues().apply { put("msg_box", box); messageId?.let { put("m_id", it) } }, null, null)
    }

    fun mmsExists(ctx: Context, transactionId: String): Boolean =
        ctx.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf("_id"), "tr_id = ?", arrayOf(transactionId), null)?.use { it.count > 0 } ?: false

    private fun writeParts(ctx: Context, id: String, parts: List<MmsPdu.Part>) {
        val partsUri = Uri.parse("content://mms/$id/part")
        parts.forEachIndexed { i, p ->
            val v = ContentValues().apply {
                put("mid", id.toLong()); put("seq", i); put("ct", p.contentType)
                p.name?.let { put("name", it) }; p.contentId?.let { put("cid", it) }; p.contentLocation?.let { put("cl", it) }
                if (p.contentType.startsWith("text/") || p.contentType == "application/smil") {
                    put("chset", p.charset ?: 106); put("text", String(p.data, MmsPdu.charsetFor(p.charset)))
                }
            }
            val pu = ctx.contentResolver.insert(partsUri, v) ?: return@forEachIndexed
            if (!(p.contentType.startsWith("text/") || p.contentType == "application/smil")) {
                ctx.contentResolver.openOutputStream(pu)?.use { it.write(p.data) }
            }
        }
    }

    private fun writeAddr(ctx: Context, id: String, address: String, type: Int) {
        ctx.contentResolver.insert(Uri.parse("content://mms/$id/addr"), ContentValues().apply {
            put("address", address); put("type", type); put("charset", 106); put("msg_id", id.toLong())
        })
    }

    fun samePhone(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        val x = a.filter(Char::isDigit); val y = b.filter(Char::isDigit)
        return x.isNotEmpty() && y.isNotEmpty() && (x.takeLast(10) == y.takeLast(10))
    }
}
