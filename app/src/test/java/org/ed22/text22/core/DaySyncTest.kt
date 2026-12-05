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

    private fun today(log: SecureLog) = log.localDate(System.currentTimeMillis())
    private val pic = AttachmentInfo("image/jpeg", 10, "abc", "d1", mapOf("porn" to 0.9), "hidden")

    @Test fun dayRowHasCountsAndFlagsButNoNamesNumbersOrText() {
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "hi"))
        log.append("message", msg("S1", "out", "+15550001", "hey", uri = "content://sms/9"))
        log.append("message", msg("S2", "in", "+15550002", "other child"))
        val picSeq = log.append("message", msg("S1", "in", "+15550003", "pic", att = listOf(pic, pic.copy(sha256 = "def"))))
        val sosSeq = log.append("message", msg("S1", "out", "911", "help") + ("emergency" to true))
        log.append("message_status", mapOf("providerUri" to "content://sms/9", "status" to "delivered"))
        log.append("message", msg("", "in", "+15550004", "nobody signed in"))
        val e = DaySync.buildEntry(log.readSegment(today(log)), "S1", "1.0.1", "22text-abc")!!
        assertEquals(setOf("platform", "appVersion", "metrics", "flags"), e.keys)
        val m = e["metrics"].asMap()
        assertEquals(4L, m["messages"]); assertEquals(2L, m["received"]); assertEquals(2L, m["sent"])
        assertEquals(2L, m["hidden"]); assertEquals(1L, m["emergency"]); assertEquals(1L, m["mms"])
        assertEquals(2L, m["flagged"])                                         // one emergency text + one picture flag (same action once)
        val flags = e["flags"] as List<*>
        assertEquals(listOf("22text-abc_$sosSeq" to "emergency", "22text-abc_$picSeq" to "hidden"),
            flags.map { it.asMap()["msgId"] to it.asMap()["why"] })               // newest first
        assertEquals(listOf("text", "picture"), flags.map { it.asMap()["kind"] })
        assertEquals("private/22text/messages/22text-abc_$picSeq", flags[1].asMap()["ref"])
        assertEquals(setOf("msgId", "at", "kind", "why", "ref"), flags[0].asMap().keys)
        val all = Json.encode(e)
        assertFalse(all.contains("+1555"))
        for (bad in listOf("911", "hi", "help", "pic", "Mom")) assertFalse(bad, all.contains("\"$bad\""))
        assertNull(DaySync.buildEntry(log.readSegment(today(log)), "S9", "1"))
    }

    @Test fun flagsAreCappedButCounted() {
        val log = SecureLog(tmp(), key)
        repeat(250) { log.append("message", msg("S1", "in", "+15550001", "x", att = listOf(pic))) }
        val e = DaySync.buildEntry(log.readSegment(today(log)), "S1", "1", "i")!!
        assertEquals(DaySync.MAX_FLAGS, (e["flags"] as List<*>).size)
        assertEquals(250L, e["metrics"].asMap()["flagged"])
    }

    @Test fun messageDocsCarryContactTextAndPictureMetadata() {
        val log = SecureLog(tmp(), key)
        val a = log.append("message", msg("S1", "in", "+15550001", "hi", att = listOf(pic, pic.copy(action = null, scores = mapOf("porn" to 0.01)))))
        val b = log.append("message", msg("S1", "out", "+15550001", "hey", uri = "content://sms/9").let { it + ("to" to listOf("+15550001", "+15550009")) })
        log.append("message_status", mapOf("providerUri" to "content://sms/9", "status" to "delivered"))
        log.append("message", msg("S2", "in", "+15550002", "other child"))
        val date = today(log)
        val docs = DaySync.buildMessages(log.readSegment(date), "S1", date, "22text-abc", nameOf = { if (it == "+15550001") "Mom" else null })
        assertEquals(listOf("22text-abc_$b", "22text-abc_$a"), docs.keys.toList())
        val out = docs["22text-abc_$b"]!!
        assertEquals(setOf("v", "studentId", "date", "at", "installId", "logSeq", "dir", "contact", "others", "text", "textTruncated",
            "codesRedacted", "status", "emergency", "attachments"), out.keys)
        assertEquals("S1", out["studentId"]); assertEquals(date, out["date"]); assertEquals(b, out["logSeq"]); Instant.parse(out["at"] as String)
        assertEquals("out", out["dir"]); assertEquals(mapOf("name" to "Mom", "number" to "+15550001"), out["contact"])
        assertEquals(listOf("+15550009"), out["others"]); assertEquals("hey", out["text"]); assertEquals("delivered", out["status"])
        val inn = docs["22text-abc_$a"]!!
        assertEquals("in", inn["dir"]); assertEquals("received", inn["status"])
        val atts = inn["attachments"] as List<*>
        assertEquals(2, atts.size)                                              // every picture, as metadata
        assertEquals(setOf("type", "size", "dHash", "explicit", "suggestive", "action", "ref"), atts[0].asMap().keys)
        assertEquals(0.9, atts[0].asMap()["explicit"]); assertEquals("hidden", atts[0].asMap()["action"])
        assertEquals("mms-part:$a.0", atts[0].asMap()["ref"]); assertNull(atts[1].asMap()["action"])
        assertFalse(Json.encode(docs).contains("\"abc\"")); assertFalse(Json.encode(docs).contains("sha256"))   // no SHA-256
        assertEquals("students/S1/private/22text/messages/22text-abc_7", DaySync.messagePath("S1", DaySync.msgId("22text-abc", 7)))
    }

    @Test fun textIsCappedAt2000Characters() {
        val log = SecureLog(tmp(), key)
        val long = "\uD83D\uDE00".repeat(1500)                                   // 3,000 chars
        log.append("message", msg("S1", "in", "+15550001", long))
        log.append("message", msg("S1", "in", "+15550001", "short"))
        val date = today(log)
        val docs = DaySync.buildMessages(log.readSegment(date), "S1", date, "i").values.toList()
        assertEquals("short", docs[0]["text"]); assertEquals(false, docs[0]["textTruncated"])
        assertEquals(DaySync.MAX_TEXT_CHARS, (docs[1]["text"] as String).length); assertEquals(true, docs[1]["textTruncated"])
        assertEquals("ab", DaySync.cutChars("ab\uD83D\uDE00", 3))                  // never splits a pair
    }

    private class Kiosk {
        val calls = mutableListOf<Triple<String, String, Map<String, Any?>>>()
        var answer = DaySync.Ack(false, false, "offline")
        fun send(sid: String, date: String, wire: String): DaySync.Ack { calls += Triple(sid, date, Json.parseObject(wire)); return answer }
        fun msgs(i: Int = calls.size - 1) = (calls[i].third["messages"] as List<*>)
    }

    @Test fun flushSendsDayRowWithOnlyNewOrChangedMessages() {
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "hi"))
        log.append("message", msg("S2", "out", "+15550002", "yo", uri = "content://sms/5"))
        log.append("message", msg("", "in", "+15550003", "local only"))
        val k = Kiosk(); var avail = true
        val sync = DaySync(log, File(tmp(), "state.json"), k::send, { avail }, installId = "22text-abc", appVersion = "1.0.1")
        avail = false
        assertTrue(sync.flush().offline); assertEquals(0, k.calls.size)
        avail = true
        assertEquals(2, sync.flush().failed); assertEquals(listOf("S1", "S2"), k.calls.map { it.first })
        val w = k.calls[0].third
        assertEquals("22text-abc", w["installId"]); Instant.parse(w["at"] as String)
        assertEquals("hi", k.msgs(0)[0].asMap()["text"])
        assertFalse(w["entry"].asMap().containsKey("messages"))
        k.answer = DaySync.Ack.of("ok")
        assertEquals(2, sync.flush().uploaded)
        k.calls.clear()
        sync.flush(); assertEquals(0, k.calls.size)                                          // unchanged -> not re-sent
        log.append("message", msg("S1", "out", "+15550001", "again"))
        sync.flush(); assertEquals(listOf("S1"), k.calls.map { it.first })                  // only the changed day...
        assertEquals(listOf("again"), k.msgs().map { it.asMap()["text"] })                   // ...and only the new message
        log.append("message_status", mapOf("providerUri" to "content://sms/5", "status" to "delivered"))
        k.calls.clear(); sync.flush()
        assertEquals(listOf("delivered"), k.msgs().map { it.asMap()["status"] })             // a status change rewrites that doc
        k.answer = DaySync.Ack.of("denied", "not_this_child")
        log.append("message", msg("S2", "in", "+15550002", "x"))
        k.calls.clear(); assertEquals(1, sync.flush().denied)
        k.calls.clear(); sync.flush(); assertEquals(0, k.calls.size)                        // denied is not retried
        assertEquals("org.ed22.text22", DaySync.PKG); assertEquals("app:org.ed22.text22", DaySync.TOOL_ID)
        assertEquals("students/S1/team/portfolio/activity/22text:2026-11-29", DaySync.path("S1", "2026-11-29"))
    }

    @Test fun notCreatorHoldsMessagesWithoutLooping() {
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "hi"))
        val k = Kiosk().apply { answer = DaySync.Ack.of("denied", "not_creator") }
        var t = System.currentTimeMillis()
        val sync = DaySync(log, File(tmp(), "state.json"), k::send, { true }, installId = "i", now = { t })
        val r = sync.flush()
        assertEquals(1, r.held); assertEquals(0, r.denied); assertEquals(1, k.calls.size)
        k.calls.clear()
        repeat(5) { sync.flush() }; assertEquals(0, k.calls.size)                            // held: no loop
        // a new message: one call carrying only it (the day row changed), then held too
        log.append("message", msg("S1", "out", "+15550001", "yo"))
        sync.flush(); assertEquals(listOf("yo"), k.msgs().map { it.asMap()["text"] })
        k.calls.clear(); sync.flush(); assertEquals(0, k.calls.size)
        // a day later (rule deployed, say): every held message is retried once, and accepted
        t += DaySync.NOT_CREATOR_RETRY_MS; k.answer = DaySync.Ack.of("ok")
        sync.flush(); assertEquals(setOf("hi", "yo"), k.msgs().map { it.asMap()["text"] }.toSet())
        k.calls.clear(); t += DaySync.NOT_CREATOR_RETRY_MS; sync.flush(); assertEquals(0, k.calls.size)
    }

    @Test fun bigDaysGoInSeveralCalls() {
        val log = SecureLog(tmp(), key)
        repeat(450) { log.append("message", msg("S1", "in", "+15550001", "m$it")) }
        val big = "\u00e9".repeat(2000)                                          // 4,000 bytes each
        repeat(200) { log.append("message", msg("S2", "in", "+15550002", big)) }
        val sync = DaySync(log, File(tmp(), "s.json"), { _, _, _ -> DaySync.Ack(true) }, { true }, installId = "i")
        val calls = sync.pending()
        val s1 = calls.filter { it.key.startsWith("S1|") }; val s2 = calls.filter { it.key.startsWith("S2|") }
        assertEquals(listOf(400, 50), s1.map { it.msgIds.size })
        assertTrue(s2.size >= 2); assertEquals(200, s2.sumOf { it.msgIds.size })
        assertTrue(calls.all { DaySync.utf8(it.wire) <= 700_000 && it.msgIds.size <= DaySync.MAX_MESSAGES })
        sync.flush(); assertTrue(sync.pending().isEmpty())
    }

    @Test fun pixelLikeStringsInUserTextAreNeutralised() {
        assertEquals("see data :image/png and blob : and x; base64,AA", DaySync.safe("see data:image/png and blob: and x;base64,AA"))
        assertEquals("my data: 5GB left", DaySync.safe("my data: 5GB left"))
        val log = SecureLog(tmp(), key)
        log.append("message", msg("S1", "in", "+15550001", "DATA:text/html,hi blob:https://x"))
        val sync = DaySync(log, File(tmp(), "s.json"), { _, _, _ -> DaySync.Ack(true) }, { true }, installId = "i", nameOf = { "x;base64,y" })
        val wire = sync.pending().single().wire
        assertFalse(Regex("(?i)data:[a-z0-9.+-]+/|blob:|;base64,").containsMatchIn(wire))
    }

    @Test fun providerKeyIsTheSameForEveryUriShape() {
        assertEquals("s9", DaySync.providerKey("content://sms/9")); assertEquals("s9", DaySync.providerKey("content://sms/inbox/9"))
        assertEquals("m12", DaySync.providerKey("content://mms/12")); assertEquals("m12", DaySync.providerKey("content://mms/inbox/12"))
        assertNull(DaySync.providerKey(null)); assertNull(DaySync.providerKey("content://other/1"))
    }

    @Test fun deletedMessagesAreCountedAndStampedWithoutLeakingText() {
        val log = SecureLog(tmp(), key)
        val a = log.append("message", msg("S1", "in", "+15550001", "secret words", uri = "content://sms/inbox/9"))
        log.append("message", msg("S1", "out", "+15550001", "kept", uri = "content://sms/10"))
        log.append("message_hidden", mapOf("key" to "s9", "providerUri" to "content://sms/9", "studentId" to "S1"))
        val date = today(log); val entries = log.readSegment(date)
        val hides = mapOf("s9" to 1_700_000_000_000L)
        val e = DaySync.buildEntry(entries, "S1", "1", "i", hides)!!
        assertEquals(1L, e["metrics"].asMap()["deletedByChild"]); assertEquals(2L, e["metrics"].asMap()["messages"])
        assertFalse(Json.encode(e).contains("secret"))                          // the team row carries a count only
        assertFalse(DaySync.buildEntry(entries, "S1", "1", "i")!!["metrics"].asMap().containsKey("deletedByChild"))   // nothing deleted: unchanged row
        val docs = DaySync.buildMessages(entries, "S1", date, "i", hides = hides)
        assertEquals("2023-11-14T22:13:20Z", docs["i_$a"]!!["hiddenAt"]); assertEquals("secret words", docs["i_$a"]!!["text"])   // the parent still gets the text
        assertFalse(docs.values.first().containsKey("hiddenAt"))
    }

    @Test fun deletingAnEarlierDaysMessageIsReportedForThatDay() {
        val dir = tmp(); var t = System.currentTimeMillis() - 3 * SecureLog.DAY_MS
        val log = SecureLog(dir, key, now = { t })
        log.append("message", msg("S1", "in", "+15550001", "old", uri = "content://sms/9"))
        t += 3 * SecureLog.DAY_MS
        val sent = mutableListOf<Map<String, Any?>>()
        val sync = DaySync(log, File(tmp(), "s.json"), { _, _, w -> sent += Json.parseObject(w); DaySync.Ack(true) }, { true }, installId = "i", now = { t })
        sync.flush(); sent.clear()
        log.append("message_hidden", mapOf("key" to "s9", "providerUri" to "content://sms/9", "studentId" to "S1"))
        sync.flush()
        val call = sent.single()
        assertEquals(1L, call["entry"].asMap()["metrics"].asMap()["deletedByChild"])
        assertTrue((call["messages"] as List<*>).single().asMap().containsKey("hiddenAt"))
        sent.clear(); sync.flush(); assertTrue(sent.isEmpty())                  // reported once
    }
}
