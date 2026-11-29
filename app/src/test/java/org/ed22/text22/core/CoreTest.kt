package org.ed22.text22.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private fun tmp(): File = Files.createTempDirectory("22text").toFile()
    private val cfg = ReportConfig("https://us.ed22.org/project/me/cloud/security", deviceToken = "tok", schoolId = "S1", appVersion = "1.0.0")

    // ---------- MMS PDU ----------

    @Test fun sendReqRoundTrip() {
        val img = ByteArray(5000) { (it * 7).toByte() }
        val pdu = MmsPdu.encodeSendReq("T123", listOf("+15551234567", "+15557654321"), listOf(
            MmsPdu.Part("text/plain", "Hi there ✓".toByteArray(), charset = 106),
            MmsPdu.Part("image/jpeg", img),
        ), subject = "Field trip")
        val p = MmsPdu.parse(pdu)
        assertEquals(MmsPdu.SEND_REQ, p.messageType)
        assertEquals("T123", p.transactionId)
        assertEquals(listOf("+15551234567", "+15557654321"), p.to)
        assertEquals("Field trip", p.subject)
        assertEquals("application/vnd.wap.multipart.related", p.contentType)
        assertEquals(3, p.parts.size)
        assertEquals("application/smil", p.parts[0].contentType)
        assertTrue(String(p.parts[0].data).contains("part1.jpg"))
        assertEquals("Hi there ✓", p.parts[1].text)
        assertEquals("image/jpeg", p.parts[2].contentType)
        assertArrayEquals(img, p.parts[2].data)
        assertEquals("<part1.jpg>", p.parts[2].contentId)
    }

    @Test fun parsesNotificationInd() {
        val o = ByteArrayOutputStream()
        fun w(vararg b: Int) = b.forEach { o.write(it) }
        fun t(s: String) { o.write(s.toByteArray()); o.write(0) }
        w(0x8C, 0x82); w(0x98); t("TID-9"); w(0x8D, 0x92)
        val from = "+15550001111/TYPE=PLMN"
        w(0x89, from.length + 2, 0x80); t(from)
        w(0x8A, 0x80)                       // message class personal
        w(0x8E, 0x02, 0x10, 0x00)           // size 4096
        w(0x88, 0x05, 0x81, 0x03, 0x02, 0xA3, 0x00) // expiry relative
        w(0x83); t("http://mmsc.example.com/abc?id=1")
        val p = MmsPdu.parse(o.toByteArray())
        assertEquals(MmsPdu.NOTIFICATION_IND, p.messageType)
        assertEquals("TID-9", p.transactionId)
        assertEquals("+15550001111", p.from)
        assertEquals(4096L, p.messageSize)
        assertEquals("http://mmsc.example.com/abc?id=1", p.contentLocation)
    }

    @Test fun parsesRetrieveConfWithWellKnownTypesAndEncodedStrings() {
        val o = ByteArrayOutputStream()
        fun w(vararg b: Int) = b.forEach { o.write(it) }
        fun t(s: String) { o.write(s.toByteArray()); o.write(0) }
        fun uv(n: Int) { if (n >= 0x80) { w(0x80 or (n shr 7), n and 0x7f) } else w(n) }
        w(0x8C, 0x84); w(0x8D, 0x92); w(0x85, 0x04, 0x65, 0x00, 0x00, 0x00) // date
        val from = "+15550001111/TYPE=PLMN"; w(0x89, from.length + 2, 0x80); t(from)
        w(0x97); t("+15552223333/TYPE=PLMN")
        val subj = "Héllo".toByteArray(Charsets.UTF_8)
        w(0x96, subj.size + 2, 0xEA); o.write(subj); w(0)    // encoded-string with UTF-8 charset
        w(0x84, 0xA3)                                          // multipart.mixed (short form)
        w(0x02)                                                // 2 parts
        val txt = "See you at 3".toByteArray()
        uv(4); uv(txt.size); w(0x03, 0x83, 0x81, 0xEA); o.write(txt) // text/plain; charset=utf-8
        val img = ByteArray(10) { it.toByte() }
        uv(1); uv(img.size); w(0x9E); o.write(img)                   // image/jpeg
        val p = MmsPdu.parse(o.toByteArray())
        assertEquals(MmsPdu.RETRIEVE_CONF, p.messageType)
        assertEquals("+15550001111", p.from)
        assertEquals(listOf("+15552223333"), p.to)
        assertEquals("Héllo", p.subject)
        assertEquals(0x65000000L, p.dateSec)
        assertEquals(2, p.parts.size)
        assertEquals("See you at 3", p.parts[0].text)
        assertEquals("image/jpeg", p.parts[1].contentType)
        assertArrayEquals(img, p.parts[1].data)
    }

    @Test fun notifyRespParses() {
        val p = MmsPdu.parse(MmsPdu.encodeNotifyRespInd("T1"))
        assertEquals(MmsPdu.NOTIFYRESP_IND, p.messageType)
        assertEquals("T1", p.transactionId)
        assertEquals(MmsPdu.STATUS_RETRIEVED, p.status)
    }

    @Test fun longValuesUseUintvarLengths() {
        val long = "x".repeat(300)
        val p = MmsPdu.parse(MmsPdu.encodeSendReq("T", listOf("+1555"), listOf(MmsPdu.Part("text/plain", "ok".toByteArray(), name = long)), subject = "ü$long"))
        assertEquals("ü$long", p.subject)
        assertEquals(long, p.parts[1].name)
    }

    // ---------- helpers ----------

    @Test fun phoneAndRedaction() {
        assertEquals("+15551234567", Phone.normalize("+1 (555) 123-4567"))
        assertEquals("teacher@school.org", Phone.normalize("Teacher@School.org"))
        assertTrue(Phone.isEmergency("911")); assertTrue(Phone.isEmergency("988")); assertFalse(Phone.isEmergency("+15559110000"))
        assertTrue(Phone.isShortCode("72975")); assertFalse(Phone.isShortCode("+15551234567"))
        val (r1, c1) = Redactor.redactCodes("Your Google verification code is 482913. Don't share it.")
        assertTrue(c1); assertFalse(r1!!.contains("482913")); assertTrue(r1.contains("[code]"))
        val (r2, c2) = Redactor.redactCodes("Meet at room 2104 after lunch")
        assertFalse(c2); assertEquals("Meet at room 2104 after lunch", r2)
        val (r3, c3) = Redactor.redactCodes("Use code 123-456 to sign in")
        assertTrue(c3); assertFalse(r3!!.contains("123-456"))
    }

    // ---------- reporting ----------

    private fun msg(dir: String, peer: String, body: String, ts: Long, att: List<AttachmentInfo> = emptyList()) = MessageRecord(
        direction = dir, transport = if (att.isEmpty()) "sms" else "mms",
        from = if (dir == "in") peer else null, to = if (dir == "out") listOf(peer) else emptyList(),
        body = body, sentAt = ts, status = if (dir == "in") "received" else "sent", attachments = att,
    ).toMap()

    @Test fun uploaderSendsEveryMessageOnceInBatches() {
        val now = System.currentTimeMillis()
        val log = SecureLog(tmp(), key)
        repeat(450) { log.append("message", msg(if (it % 2 == 0) "in" else "out", "+1555000${it % 7}", "m$it", now)) }
        var cursor = 0L to 0L
        val posts = mutableListOf<Map<String, Any?>>()
        var status = 200
        val up = MessageUploader(log, cfg, { u, h, b ->
            assertEquals(cfg.endpoint, u); assertEquals("messages", h["X-Ed22-Report-Kind"])
            assertEquals("sha256=" + Signing.hmac("tok", b), h["X-Ed22-Signature"])
            posts += Json.parseObject(b); status
        }, { cursor }, { s, t -> cursor = s to t }, batchSize = 200)
        assertTrue(up.run())
        assertEquals(3, posts.size)
        val all = posts.flatMap { (it["messages"] as List<*>).map { m -> m.asMap() } }
        assertEquals(450, all.size)
        assertEquals((0 until 450).map { "m$it" }, all.map { it["body"] })
        assertEquals(MessageReports.BATCH_SCHEMA, posts[0]["schema"])
        // nothing new -> nothing posted
        assertTrue(up.run()); assertEquals(3, posts.size)
        // failure keeps the message queued
        log.append("message", msg("in", "+15550009", "late", now))
        status = 503; assertFalse(up.run())
        status = 200; assertTrue(up.run())
        assertEquals("late", (posts.last()["messages"] as List<*>).single().asMap()["body"])
        log.append("message_status", mapOf("providerUri" to "content://sms/5", "status" to "failed"))
        assertTrue(up.run())
        assertEquals("message_status", (posts.last()["messages"] as List<*>).single().asMap()["type"])
    }

    @Test fun dailySummaryCountsAndSendsOnce() {
        var now = System.currentTimeMillis() - 2 * SecureLog.DAY_MS
        val log = SecureLog(tmp(), key, now = { now })
        val day = log.localDate(now)
        log.append("message", msg("in", "+15550001", "hi", now))
        log.append("message", msg("out", "+15550001", "hey", now))
        log.append("message", msg("in", "+15550002", "pic", now, listOf(AttachmentInfo("image/jpeg", 1000, action = "hidden"))))
        now += 2 * SecureLog.DAY_MS
        val bodies = mutableListOf<String>()
        val rep = DailyReporter(log, cfg, { _, _, b -> bodies += b; 200 }, { MessageReports.dailySummary(cfg, log, it, now) }, now = { now })
        assertTrue(rep.runDue()); assertTrue(rep.runDue())
        val s = Json.parseObject(bodies.single { Json.parseObject(it)["date"] == day })
        val stats = s["stats"].asMap()
        assertEquals(2L, stats["received"]); assertEquals(1L, stats["sent"]); assertEquals(1L, stats["mms"])
        assertEquals(1L, stats["imagesHidden"]); assertEquals(2L, stats["uniqueContacts"])
        assertEquals(true, s["integrity"].asMap()["chainOk"])
    }

    @Test fun attachmentMetadataNeverCarriesBytes() {
        val a = AttachmentInfo("image/jpeg", 120000, Signing.sha256("x"), "00ff00ff00ff00ff", mapOf("porn" to 0.9), "hidden")
        val json = Json.encode(a.toMap())
        assertFalse(json.contains("data")); assertNull(a.toMap()["bytes"])
        assertEquals(a, AttachmentInfo.from(Json.parseObject(json)))
    }

    @Test fun logStillDetectsTampering() {
        val dir = tmp(); val log = SecureLog(dir, key)
        repeat(3) { log.append("message", msg("in", "+1", "m$it", 0)) }
        val f = dir.listFiles()!!.first { it.name.startsWith("seg-") }
        f.writeText(f.readLines().drop(1).joinToString("\n") + "\n")
        assertEquals(false, SecureLog(dir, key).integrity()["chainOk"])
    }
}
