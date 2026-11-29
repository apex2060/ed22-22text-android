package org.ed22.text22.core

import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DaySyncTest {
    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private fun tmp(): File = Files.createTempDirectory("22text-day").toFile()

    private fun msg(sid: String, dir: String, peer: String, body: String, uri: String? = null, att: List<AttachmentInfo> = emptyList()) =
        MessageRecord(
            direction = dir, transport = if (att.isEmpty()) "sms" else "mms",
            from = if (dir == "in") peer else null, to = if (dir == "out") listOf(peer) else emptyList(),
            body = body, sentAt = 0, status = if (dir == "in") "received" else "queued", attachments = att, providerUri = uri,
        ).toMap() + ("studentId" to sid)

    @Test fun entryCountsMessagesPerChildAndAppliesLatestStatus() {
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "hi"))
        log.append("message", msg("S1", "out", "+15550001", "hey", uri = "content://sms/9"))
        log.append("message", msg("S2", "in", "+15550002", "other child"))
        log.append("message", msg("S1", "in", "+15550003", "pic", att = listOf(AttachmentInfo("image/jpeg", 10, "abc", "d1", mapOf("porn" to 0.9), "hidden"))))
        log.append("message_status", mapOf("providerUri" to "content://sms/9", "status" to "delivered"))
        log.append("message", msg("", "in", "+15550004", "nobody signed in"))
        val today = log.localDate(System.currentTimeMillis())
        val e = DaySync.buildEntry(log.readSegment(today), "S1", "1.0.1", nameOf = { if (it == "+15550001") "Mom" else null })!!
        val m = e["metrics"].asMap()
        assertEquals(3L, m["messages"]); assertEquals(2L, m["received"]); assertEquals(1L, m["sent"])
        assertEquals(1L, m["hidden"]); assertEquals(1L, m["flagged"]); assertEquals(1L, m["mms"])
        val msgs = e["messages"] as List<*>
        assertEquals(listOf("pic", "hey", "hi"), msgs.map { it.asMap()["body"] }) // newest first, S1 only
        assertEquals("delivered", msgs[1].asMap()["status"])
        assertEquals(mapOf("+15550001" to "Mom"), msgs[1].asMap()["names"])
        // attachments: metadata only, never bytes / names / providers
        assertEquals(setOf("contentType", "sizeBytes", "sha256", "dHash", "scores", "action"), (msgs[0].asMap()["attachments"] as List<*>)[0].asMap().keys)
        assertEquals("Mom", (e["top"] as List<*>)[0].asMap()["label"]); assertEquals(2L, (e["top"] as List<*>)[0].asMap()["n"])
        assertNull(DaySync.buildEntry(log.readSegment(today), "S9", "1"))
    }

    @Test fun flushHandsEachChildDayOnceAndKeepsUnackedQueued() {
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "hi"))
        log.append("message", msg("S2", "out", "+15550002", "yo"))
        log.append("message", msg("", "in", "+15550003", "local only"))
        val calls = mutableListOf<Triple<String, String, Map<String, Any?>>>()
        var answer = DaySync.Ack(false, false, "offline")
        var avail = true
        val sync = DaySync(log, File(tmp(), "state.json"), { sid, date, wire -> calls += Triple(sid, date, Json.parseObject(wire)); answer },
            { avail }, installId = "22text-abc", appVersion = "1.0.1", zone = ZoneId.systemDefault())
        avail = false
        assertTrue(sync.flush().offline); assertEquals(0, calls.size)
        avail = true
        assertEquals(2, sync.flush().failed); assertEquals(listOf("S1", "S2"), calls.map { it.first })
        val w = calls[0].third
        assertEquals("22text-abc", w["installId"]); Instant.parse(w["at"] as String)
        assertEquals("hi", ((w["entry"].asMap()["messages"]) as List<*>)[0].asMap()["body"])
        answer = DaySync.Ack.of("ok")
        assertEquals(2, sync.flush().uploaded)
        calls.clear()
        assertEquals(0, sync.flush().uploaded + sync.flush().failed); assertEquals(0, calls.size) // unchanged -> not re-sent
        log.append("message", msg("S1", "out", "+15550001", "again"))
        sync.flush(); assertEquals(listOf("S1"), calls.map { it.first })                       // only the changed day
        answer = DaySync.Ack.of("denied", "not_this_child")
        log.append("message", msg("S2", "in", "+15550002", "x"))
        calls.clear(); assertEquals(1, sync.flush().denied)
        calls.clear(); sync.flush(); assertEquals(0, calls.size)                                // denied is not retried
        assertEquals("org.ed22.text22", DaySync.PKG); assertEquals("app:org.ed22.text22", DaySync.TOOL_ID)
        assertEquals("students/S1/team/portfolio/activity/22text:2026-11-29", DaySync.path("S1", "2026-11-29"))
    }

    @Test fun wireIsCutToFitAndBodiesCapped() {
        val log = SecureLog(tmp(), key)
        val big = "x".repeat(5000)
        repeat(400) { log.append("message", msg("S1", "in", "+1555000${it % 9}", big)) }
        val e = DaySync.buildEntry(log.readSegment(log.localDate(System.currentTimeMillis())), "S1", "1")!!
        val first = (e["messages"] as List<*>)[0].asMap()
        assertEquals(DaySync.MAX_BODY, (first["body"] as String).length); assertEquals(true, first["bodyTruncated"])
        assertFalse(e["messagesTruncated"] as Boolean)
        val wire = DaySync.toWire("i", Instant.now(), e)
        assertTrue(wire.length <= DaySync.MAX_WIRE_CHARS)
        val back = Json.parseObject(wire)["entry"].asMap()
        assertEquals(true, back["messagesTruncated"]); assertEquals(400L, back["metrics"].asMap()["messages"])
    }
}
