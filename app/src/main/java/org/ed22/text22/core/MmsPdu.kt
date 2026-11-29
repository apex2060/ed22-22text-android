package org.ed22.text22.core

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * Minimal OMA MMS 1.2 PDU encoder/decoder (WAP-209 / OMA-MMS-ENC + WSP encoding).
 *
 * Supports what a client needs:
 *  - encode m-send-req (multipart/related with SMIL) and m-notifyresp-ind
 *  - decode m-notification-ind, m-retrieve-conf, m-send-conf, m-delivery-ind
 */
object MmsPdu {
    // Message types
    const val SEND_REQ = 0x80
    const val SEND_CONF = 0x81
    const val NOTIFICATION_IND = 0x82
    const val NOTIFYRESP_IND = 0x83
    const val RETRIEVE_CONF = 0x84
    const val ACKNOWLEDGE_IND = 0x85
    const val DELIVERY_IND = 0x86

    const val STATUS_RETRIEVED = 0x81
    const val STATUS_DEFERRED = 0x83
    const val RESPONSE_OK = 0x80

    // Header field codes
    private const val BCC = 0x81; private const val CC = 0x82; private const val CONTENT_LOCATION = 0x83
    private const val CONTENT_TYPE = 0x84; private const val DATE = 0x85; private const val DELIVERY_REPORT = 0x86
    private const val EXPIRY = 0x88; private const val FROM = 0x89; private const val MESSAGE_CLASS = 0x8A
    private const val MESSAGE_ID = 0x8B; private const val MESSAGE_TYPE = 0x8C; private const val MMS_VERSION = 0x8D
    private const val MESSAGE_SIZE = 0x8E; private const val PRIORITY = 0x8F; private const val READ_REPORT = 0x90
    private const val RESPONSE_STATUS = 0x92; private const val STATUS = 0x95; private const val SUBJECT = 0x96
    private const val TO = 0x97; private const val TRANSACTION_ID = 0x98

    private const val VERSION_1_2 = 0x92
    private const val UTF8 = 106

    data class Part(
        val contentType: String,
        val data: ByteArray,
        val name: String? = null,
        val contentId: String? = null,
        val contentLocation: String? = null,
        val charset: Int? = null,
    ) {
        val text: String? get() = if (contentType.startsWith("text/") && contentType != "text/x-vcard") String(data, charsetFor(charset)) else null
        override fun equals(other: Any?) = other is Part && contentType == other.contentType && data.contentEquals(other.data) && name == other.name
        override fun hashCode() = contentType.hashCode() * 31 + data.contentHashCode()
    }

    data class Pdu(
        val messageType: Int,
        val transactionId: String? = null,
        val from: String? = null,
        val to: List<String> = emptyList(),
        val cc: List<String> = emptyList(),
        val subject: String? = null,
        val dateSec: Long? = null,
        val messageId: String? = null,
        val contentLocation: String? = null,
        val messageSize: Long? = null,
        val status: Int? = null,
        val responseStatus: Int? = null,
        val contentType: String? = null,
        val parts: List<Part> = emptyList(),
    )

    // ---------------- encoding ----------------

    private class W {
        val out = ByteArrayOutputStream()
        fun b(v: Int) = out.write(v and 0xff)
        fun bytes(a: ByteArray) = out.write(a, 0, a.size)
        fun text(s: String) { val a = s.toByteArray(Charsets.UTF_8); if (a.isNotEmpty() && (a[0].toInt() and 0xff) >= 0x80) b(0x7F); bytes(a); b(0) }
        fun quoted(s: String) { b(0x22); bytes(s.toByteArray(Charsets.UTF_8)); b(0) }
        fun uintvar(n: Long) {
            var v = n; val tmp = ArrayList<Int>()
            do { tmp.add((v and 0x7f).toInt()); v = v ushr 7 } while (v > 0)
            for (i in tmp.indices.reversed()) b(tmp[i] or if (i > 0) 0x80 else 0)
        }
        fun valueLength(n: Int) { if (n < 31) b(n) else { b(31); uintvar(n.toLong()) } }
        fun longInt(v: Long) {
            val tmp = ArrayList<Int>(); var x = v
            do { tmp.add((x and 0xff).toInt()); x = x ushr 8 } while (x > 0)
            b(tmp.size); for (i in tmp.indices.reversed()) b(tmp[i])
        }
        fun encodedString(s: String) {
            if (s.all { it.code < 0x80 }) { text(s); return }
            val inner = W().apply { b(0x80 or UTF8); text(s) }.out.toByteArray()
            valueLength(inner.size); bytes(inner)
        }
        fun sized(inner: W) { val a = inner.out.toByteArray(); valueLength(a.size); bytes(a) }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /** Formats an address the way MMSCs expect: "+15551234567/TYPE=PLMN" or an email. */
    fun address(a: String): String = if (a.contains('@') || a.contains("/TYPE=")) a else "$a/TYPE=PLMN"

    /** Builds an m-send-req. Parts are wrapped with a generated SMIL layout. */
    fun encodeSendReq(transactionId: String, to: List<String>, parts: List<Part>, subject: String? = null, dateSec: Long? = null): ByteArray {
        require(to.isNotEmpty()) { "No recipients" }
        val w = W()
        w.b(MESSAGE_TYPE); w.b(SEND_REQ)
        w.b(TRANSACTION_ID); w.text(transactionId)
        w.b(MMS_VERSION); w.b(VERSION_1_2)
        dateSec?.let { w.b(DATE); w.longInt(it) }
        w.b(FROM); w.b(1); w.b(0x81) // insert-address-token: the MMSC fills in our number
        for (r in to) { w.b(TO); w.encodedString(address(r)) }
        subject?.takeIf { it.isNotBlank() }?.let { w.b(SUBJECT); w.encodedString(it) }
        w.b(MESSAGE_CLASS); w.b(0x80)   // personal
        w.b(PRIORITY); w.b(0x81)        // normal
        w.b(DELIVERY_REPORT); w.b(0x81) // no
        w.b(READ_REPORT); w.b(0x81)     // no

        val named = parts.mapIndexed { i, p ->
            val ext = when { p.contentType == "text/plain" -> "txt"; p.contentType.contains("jpeg") -> "jpg"; else -> p.contentType.substringAfter('/').substringBefore(';') }
            val n = p.name ?: if (p.contentType == "text/plain") "text$i.txt" else "part$i.$ext"
            p.copy(name = n, contentId = p.contentId ?: "<$n>", contentLocation = p.contentLocation ?: n)
        }
        val smil = Part("application/smil", buildSmil(named).toByteArray(), "smil.xml", "<smil>", "smil.xml", UTF8)
        val all = listOf(smil) + named

        w.b(CONTENT_TYPE)
        w.sized(W().apply {
            b(0x80 or 0x33)                     // application/vnd.wap.multipart.related
            b(0x80 or 0x0A); text("<smil>")     // start
            b(0x80 or 0x09); text("application/smil") // type
        })
        w.uintvar(all.size.toLong())
        for (p in all) {
            val ct = W().apply {
                sized(W().apply {
                    text(p.contentType)
                    if (p.contentType.startsWith("text/") || p.contentType == "application/smil") { b(0x80 or 0x01); b(0x80 or (p.charset ?: UTF8)) }
                    p.name?.let { b(0x80 or 0x05); text(it) }
                })
            }.toByteArray()
            val hdr = W().apply {
                p.contentId?.let { b(0xC0); quoted(it) }
                p.contentLocation?.let { b(0x8E); text(it) }
            }.toByteArray()
            w.uintvar((ct.size + hdr.size).toLong()); w.uintvar(p.data.size.toLong())
            w.bytes(ct); w.bytes(hdr); w.bytes(p.data)
        }
        return w.toByteArray()
    }

    private fun buildSmil(parts: List<Part>): String {
        val hasImage = parts.any { it.contentType.startsWith("image/") || it.contentType.startsWith("video/") }
        val sb = StringBuilder("<smil><head><layout><root-layout/>")
        if (hasImage) sb.append("<region id=\"Image\" fit=\"meet\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\"/>")
        sb.append("<region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\"/></layout></head><body>")
        for (p in parts) {
            val src = p.contentLocation ?: p.name
            val tag = when {
                p.contentType.startsWith("image/") -> "img region=\"Image\""
                p.contentType.startsWith("video/") -> "video region=\"Image\""
                p.contentType.startsWith("audio/") -> "audio"
                p.contentType.startsWith("text/") -> "text region=\"Text\""
                else -> "ref"
            }
            sb.append("<par dur=\"5000ms\"><$tag src=\"$src\"/></par>")
        }
        return sb.append("</body></smil>").toString()
    }

    /** Builds an m-notifyresp-ind, telling the MMSC the message was retrieved. */
    fun encodeNotifyRespInd(transactionId: String, status: Int = STATUS_RETRIEVED): ByteArray = W().apply {
        b(MESSAGE_TYPE); b(NOTIFYRESP_IND)
        b(TRANSACTION_ID); text(transactionId)
        b(MMS_VERSION); b(VERSION_1_2)
        b(STATUS); b(status)
        b(0x91); b(0x81) // report-allowed: no
    }.toByteArray()

    // ---------------- decoding ----------------

    private class R(val a: ByteArray, var p: Int = 0, val end: Int = a.size) {
        fun has() = p < end
        fun peek() = a[p].toInt() and 0xff
        fun read() = a[p++].toInt() and 0xff
        fun uintvar(): Long { var v = 0L; while (true) { val x = read(); v = (v shl 7) or (x and 0x7f).toLong(); if (x and 0x80 == 0) return v } }
        fun valueLength(): Int { val x = read(); return when { x < 31 -> x; x == 31 -> uintvar().toInt(); else -> throw IllegalArgumentException("Bad value-length $x") } }
        fun textBytes(): ByteArray {
            if (has() && (peek() == 0x7F || peek() == 0x22)) p++
            val s = p; while (p < end && a[p].toInt() != 0) p++
            val out = a.copyOfRange(s, p); if (p < end) p++
            return out
        }
        fun text(cs: Charset = Charsets.UTF_8) = String(textBytes(), cs)
        fun longInt(): Long { val n = read(); var v = 0L; repeat(n) { v = (v shl 8) or read().toLong() }; return v }
        fun integer(): Long = if (peek() >= 0x80) (read() and 0x7f).toLong() else longInt()
        fun encodedString(): String {
            val x = peek()
            if (x < 32) {
                val len = valueLength(); val stop = p + len
                val cs = charsetFor(integer().toInt())
                val s = String(textBytes(), cs); p = stop; return s
            }
            return text()
        }
        fun skipValue() {
            val x = peek()
            when {
                x < 31 -> { p++; p += x }
                x == 31 -> { p++; p += uintvar().toInt() }
                x < 128 -> textBytes()
                else -> p++
            }
        }
    }

    private class ContentType(val media: String, val params: Map<String, String>)

    private fun contentType(r: R): ContentType {
        val x = r.peek()
        if (x >= 0x80) return ContentType(WELL_KNOWN[r.read() and 0x7f] ?: "application/octet-stream", emptyMap())
        if (x >= 32) return ContentType(r.text(), emptyMap())
        val len = r.valueLength(); val stop = r.p + len
        val m = r.peek()
        val media = when {
            m >= 0x80 -> WELL_KNOWN[r.read() and 0x7f] ?: "application/octet-stream"
            m < 31 -> WELL_KNOWN[r.longInt().toInt()] ?: "application/octet-stream"
            else -> r.text()
        }
        val params = HashMap<String, String>()
        while (r.p < stop) {
            val k = r.peek()
            if (k >= 0x80) {
                r.p++
                when (k and 0x7f) {
                    0x01 -> params["charset"] = if (r.peek() == 0x80) { r.p++; "$UTF8" } else r.integer().toString()
                    0x05, 0x17 -> params["name"] = r.text()
                    0x06, 0x18 -> params["filename"] = r.text()
                    0x09 -> params["type"] = if (r.peek() >= 0x80) (WELL_KNOWN[r.read() and 0x7f] ?: "") else r.text()
                    0x0A, 0x19 -> params["start"] = r.text()
                    else -> r.skipValue()
                }
            } else {
                val name = r.text().lowercase()
                val v = r.peek()
                params[name] = if (v >= 0x80 || v < 31) r.integer().toString() else r.text()
            }
        }
        r.p = stop
        return ContentType(media, params)
    }

    fun parse(bytes: ByteArray): Pdu {
        val r = R(bytes)
        var type = -1; var tid: String? = null; var from: String? = null; val to = ArrayList<String>(); val cc = ArrayList<String>()
        var subject: String? = null; var date: Long? = null; var mid: String? = null; var loc: String? = null
        var size: Long? = null; var status: Int? = null; var resp: Int? = null; var ct: ContentType? = null
        while (r.has() && ct == null) {
            val f = r.read()
            when (f) {
                MESSAGE_TYPE -> type = r.read()
                TRANSACTION_ID -> tid = r.text()
                MMS_VERSION -> r.read()
                FROM -> { val len = r.valueLength(); val stop = r.p + len; if (r.read() == 0x80) from = r.encodedString(); r.p = stop }
                TO -> to += r.encodedString()
                CC -> cc += r.encodedString()
                BCC -> r.encodedString()
                SUBJECT -> subject = r.encodedString()
                DATE -> date = r.longInt()
                MESSAGE_ID -> mid = r.text()
                CONTENT_LOCATION -> loc = r.text()
                MESSAGE_SIZE -> size = r.integer()
                STATUS -> status = r.read()
                RESPONSE_STATUS -> resp = r.read()
                CONTENT_TYPE -> ct = contentType(r)
                else -> if (f >= 0x80) r.skipValue() else { r.p--; r.text(); r.text() } // application header
            }
        }
        val parts = ArrayList<Part>()
        if (ct != null && ct.media.contains("multipart") && r.has()) {
            val n = r.uintvar().toInt()
            repeat(n) {
                val hl = r.uintvar().toInt(); val dl = r.uintvar().toInt()
                val hs = r.p
                val pct = contentType(r)
                var cid: String? = null; var cloc: String? = null
                while (r.p < hs + hl) {
                    val h = r.peek()
                    if (h >= 0x80) {
                        r.p++
                        when (h) { 0x8E -> cloc = r.text(); 0xC0 -> cid = r.text(); else -> r.skipValue() }
                    } else { r.text(); r.text() }
                }
                r.p = hs + hl
                val data = bytes.copyOfRange(r.p, minOf(r.p + dl, bytes.size)); r.p += dl
                parts += Part(pct.media.lowercase(), data, pct.params["name"] ?: pct.params["filename"], cid, cloc, pct.params["charset"]?.toIntOrNull())
            }
        } else if (ct != null && r.has()) {
            parts += Part(ct.media.lowercase(), bytes.copyOfRange(r.p, bytes.size), charset = ct.params["charset"]?.toIntOrNull())
        }
        return Pdu(type, tid, from?.substringBefore("/TYPE="), to.map { it.substringBefore("/TYPE=") }, cc.map { it.substringBefore("/TYPE=") },
            subject, date, mid, loc, size, status, resp, ct?.media, parts)
    }

    fun charsetFor(mib: Int?): Charset = when (mib) {
        3 -> Charsets.US_ASCII; 4 -> Charsets.ISO_8859_1; 1000, 1015 -> Charsets.UTF_16
        1013 -> Charsets.UTF_16BE; 1014 -> Charsets.UTF_16LE
        17 -> runCatching { Charset.forName("Shift_JIS") }.getOrDefault(Charsets.UTF_8)
        2026 -> runCatching { Charset.forName("Big5") }.getOrDefault(Charsets.UTF_8)
        else -> Charsets.UTF_8
    }

    /** WSP well-known content types (Table 40, the subset MMS uses). */
    private val WELL_KNOWN: Map<Int, String> = listOf(
        "*/*", "text/*", "text/html", "text/plain", "text/x-hdml", "text/x-ttml", "text/x-vcalendar", "text/x-vcard",
        "text/vnd.wap.wml", "text/vnd.wap.wmlscript", "text/vnd.wap.wta-event", "multipart/*", "multipart/mixed",
        "multipart/form-data", "multipart/byterantes", "multipart/alternative", "application/*", "application/java-vm",
        "application/x-www-form-urlencoded", "application/x-hdmlc", "application/vnd.wap.wmlc", "application/vnd.wap.wmlscriptc",
        "application/vnd.wap.wta-eventc", "application/vnd.wap.uaprof", "application/vnd.wap.wtls-ca-certificate",
        "application/vnd.wap.wtls-user-certificate", "application/x-x509-ca-cert", "application/x-x509-user-cert",
        "image/*", "image/gif", "image/jpeg", "image/tiff", "image/png", "image/vnd.wap.wbmp",
        "application/vnd.wap.multipart.*", "application/vnd.wap.multipart.mixed", "application/vnd.wap.multipart.form-data",
        "application/vnd.wap.multipart.byteranges", "application/vnd.wap.multipart.alternative", "application/xml",
        "text/xml", "application/vnd.wap.wbxml", "application/x-x968-cross-cert", "application/x-x968-ca-cert",
        "application/x-x968-user-cert", "text/vnd.wap.si", "application/vnd.wap.sic", "text/vnd.wap.sl",
        "application/vnd.wap.slc", "text/vnd.wap.co", "application/vnd.wap.coc", "application/vnd.wap.multipart.related",
    ).mapIndexed { i, s -> i to s }.toMap() + mapOf(0x3E to "application/vnd.wap.mms-message")
}
