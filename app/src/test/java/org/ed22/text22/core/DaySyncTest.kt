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
        assertFalse(msgs[1].asMap().containsKey("names"))                    // names live in contacts[] only
        // flagged attachments only, metadata only: no bytes, no SHA-256, no raw scores
        val a = (msgs[0].asMap()["attachments"] as List<*>)[0].asMap()
        assertEquals(setOf("contentType", "sizeBytes", "dHash", "explicit", "suggestive", "action"), a.keys)
        assertEquals(0.9, a["explicit"]); assertEquals("hidden", a["action"])
        assertEquals("Mom", (e["contacts"] as List<*>)[0].asMap()["name"])
        assertEquals("Mom", (e["top"] as List<*>)[0].asMap()["label"]); assertEquals(2L, (e["top"] as List<*>)[0].asMap()["n"])
        assertEquals("+15550003", (e["top"] as List<*>)[1].asMap()["label"]) // no name -> the number (always a string)
        assertTrue((e["top"] as List<*>).all { it.asMap()["label"] is String && it.asMap()["n"] is Number })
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

    @Test fun unflaggedPicturesAreCountedNotListed() {
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "pic", att = listOf(AttachmentInfo("image/jpeg", 10, "abc", "d1", mapOf("porn" to 0.01), null))))
        val e = DaySync.buildEntry(log.readSegment(log.localDate(System.currentTimeMillis())), "S1", "1")!!
        assertEquals(emptyList<Any>(), (e["messages"] as List<*>)[0].asMap()["attachments"])
        assertEquals(1L, e["metrics"].asMap()["mms"]); assertEquals(0L, e["metrics"].asMap()["flagged"])
    }

    @Test fun pixelLikeStringsInUserTextAreNeutralised() {
        assertEquals("see data :image/png and blob : and x; base64,AA", DaySync.safe("see data:image/png and blob: and x;base64,AA"))
        assertEquals("my data: 5GB left", DaySync.safe("my data: 5GB left"))
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "DATA:text/html,hi blob:https://x"))
        val sync = DaySync(log, File(tmp(), "s.json"), { _, _, _ -> DaySync.Ack(true) }, { true }, installId = "i")
        val wire = sync.pending().single().third
        assertFalse(Regex("(?i)data:[a-z0-9.+-]+/|blob:|;base64,").containsMatchIn(wire))
    }

    @Test fun fullTextAndContactNamesAreReported() {
        val log = SecureLog(tmp(), key)
        val long = "Practice moved to 4pm. ".repeat(300)                // ~6,900 chars: a long multipart SMS, kept whole
        log.append("message", msg("S1", "in", "+15550001", long))
        val e = DaySync.buildEntry(log.readSegment(log.localDate(System.currentTimeMillis())), "S1", "1", nameOf = { "Coach Lee" })!!
        assertEquals(long, (e["messages"] as List<*>)[0].asMap()["body"])
        assertEquals("Coach Lee", (e["contacts"] as List<*>)[0].asMap()["name"])
        assertEquals("Coach Lee", (e["top"] as List<*>)[0].asMap()["label"])
        // only a pathological single body is cut, by UTF-8 bytes, on a character boundary
        val huge = "\uD83D\uDE00".repeat(30_000)                           // 120,000 bytes
        val cut = DaySync.cutUtf8(huge, DaySync.MAX_BODY_BYTES)
        assertEquals(DaySync.MAX_BODY_BYTES, DaySync.utf8(cut)); assertEquals(0, cut.length % 2)
    }

    @Test fun wireIsCutToFitAndBodiesCapped() {
        val log = SecureLog(tmp(), key)
        val big = "\uD83D\uDE00".repeat(2500)   // 5,000 chars, 10,000 UTF-8 bytes
        repeat(400) { log.append("message", msg("S1", "in", "+1555000${it % 9}", big)) }
        val e = DaySync.buildEntry(log.readSegment(log.localDate(System.currentTimeMillis())), "S1", "1")!!
        val first = (e["messages"] as List<*>)[0].asMap()
        assertEquals(big, first["body"]); assertEquals(false, first["bodyTruncated"]) // full text, no character cap
        // 400 x 2000 chars x 2 bytes/char ~ 1.6 MB of UTF-8 -> cut to the byte cap, not a character count
        assertFalse(e["messagesTruncated"] as Boolean)
        val wire = DaySync.toWire("i", Instant.now(), e)
        val back = Json.parseObject(wire)["entry"].asMap()
        assertTrue(DaySync.utf8(Json.encode(back)) <= DaySync.MAX_ENTRY_BYTES)
        assertTrue(DaySync.utf8(wire) <= 700_000)
        assertTrue((back["messages"] as List<*>).size in 1 until 400)       // the oldest were dropped, newest kept
        assertEquals(true, back["messagesTruncated"]); assertEquals(400L, back["metrics"].asMap()["messages"])
    }
}
