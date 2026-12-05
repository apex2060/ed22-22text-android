package org.ed22.text22.core

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Hands each child's 22 Text day to the Little Explorer kiosk (generic app bridge). REPORTING-SPEC.md rev 3:
 *
 *   day row (team-visible, like all activity)   students/{studentId}/team/portfolio/activity/22text:{YYYY-MM-DD}
 *                                               installs.{installId} = [buildEntry]: platform, appVersion, metrics, flags
 *                                               (counts and flag categories only: no names, numbers or text)
 *   message docs (createdBy parent only)        students/{studentId}/private/22text/messages/{installId}_{logSeq}
 *                                               = [buildMessages]: contact, text, picture metadata + ref (no pixels)
 *
 * Wire (one putDay call): {"at", "installId", "entry", "messages": [message docs new or changed since the last ok]}.
 * The kiosk writes the day row first, then the messages in one batch (full replace). At most [MAX_MESSAGES] messages
 * and ~[MAX_WIRE_BYTES] per call; a day with more goes in several calls.
 *
 * The local SecureLog is the source and is never changed. State keeps, per child-day, the hash of the last accepted
 * entry and of each accepted message doc, so only what changed is resent (a status change rewrites that message doc).
 * Answers:
 *  - ok / queued: accepted.
 *  - denied not_creator: the day row was written, the messages were refused (the kiosk's account isn't the student's
 *    createdBy parent, or the private/ rule isn't deployed yet). Those messages are held, not looped: retried at most
 *    once per [NOT_CREATOR_RETRY_MS] while the day is within the lookback, so they arrive once the rule/parent is right.
 *  - any other denied (permission_denied, too_large, bad_doc, pixels...): that day is dropped, never retried.
 *  - error / no answer: retried on the next flush, at most [MAX_ATTEMPTS] times for the same content.
 * Messages without a studentId (no kiosk / nobody signed in) stay local only.
 */
class DaySync(
    private val log: SecureLog,
    private val stateFile: File,
    /** Hands one wire to the kiosk. */
    private val send: (studentId: String, date: String, wire: String) -> Ack,
    /** True when the kiosk is installed, verified and signed in (else everything stays queued). */
    private val available: () -> Boolean,
    private val installId: String,
    private val appVersion: String = "",
    /** Contact name for an address, or null (Android contacts; empty in tests). */
    private val nameOf: (String) -> String? = { null },
    private val lookbackDays: Int = 14,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** The kiosk's answer for one call. ok = accepted (written, or queued in the kiosk's Firestore cache). */
    data class Ack(val ok: Boolean, val denied: Boolean = false, val reason: String = "") {
        /** Day row written, message docs refused (createdBy-only rule). */
        val notCreator get() = denied && reason == NOT_CREATOR
        companion object {
            fun of(result: String?, reason: String? = null): Ack = when (result) {
                "ok", "queued" -> Ack(true, reason = result)
                "denied" -> Ack(false, true, reason ?: "denied")
                else -> Ack(false, false, reason ?: result ?: "no_answer")
            }
        }
    }

    data class Result(val uploaded: Int, val failed: Int, val denied: Int, val queued: Int, val offline: Boolean = false,
                      /** Message docs refused as not_creator this flush (held for a later retry). */
                      val held: Int = 0)

    /** One putDay to make: [msgIds] -> doc hash for the messages it carries. */
    data class Call(val key: String, val entryHash: String, val sig: String, val wire: String, val msgIds: Map<String, String>)

    companion object {
        const val PKG = "org.ed22.text22"
        const val TOOL_ID = "app:$PKG"
        const val DOC_PREFIX = "22text"
        const val MESSAGES_PATH = "private/22text/messages"
        const val NOT_CREATOR = "not_creator"
        /** Kiosk: at most 400 message docs per putDay. */
        const val MAX_MESSAGES = 400
        /** One wire's target size (kiosk refuses over 700,000 UTF-8 bytes). */
        const val MAX_WIRE_BYTES = 600_000
        /** Message text kept per doc (spec-change-per-message §5: max 2,000 characters; textTruncated when cut). */
        const val MAX_TEXT_CHARS = 2_000
        /** Day row: newest flags kept per install (metrics.flagged stays the full count). */
        const val MAX_FLAGS = 200
        const val MAX_ATTEMPTS = 20
        const val NOT_CREATOR_RETRY_MS = 24L * 60 * 60 * 1000

        /** The kiosk bridge refuses any wire containing these (no-pixels rule); user text is neutralised so a day isn't lost. */
        private val NO_PIXELS = Regex("(?i)(data):([a-z0-9.+-]+/)|(blob):|;(base64),")
        fun safe(s: String?): String? = s?.replace(NO_PIXELS) { m ->
            val g = m.groupValues
            when {
                g[1].isNotEmpty() -> "${g[1]} :${g[2]}"
                g[3].isNotEmpty() -> "${g[3]} :"
                else -> "; ${g[4]},"
            }
        }

        fun utf8(s: String): Int = s.toByteArray(Charsets.UTF_8).size

        /** [s] cut to at most [max] chars, never splitting a surrogate pair. */
        fun cutChars(s: String, max: Int): String =
            if (s.length <= max) s else s.substring(0, if (Character.isHighSurrogate(s[max - 1])) max - 1 else max)

        private val PROVIDER = Regex("""^content://(sms|mms)/(?:[a-z]+/)?(\d+)$""")

        /** Stable key of a system SMS/MMS row ("s9", "m12") from its provider URI (content://sms/9, content://mms/inbox/12), or null. */
        fun providerKey(uri: String?): String? = PROVIDER.find(uri.orEmpty())?.let { (if (it.groupValues[1] == "sms") "s" else "m") + it.groupValues[2] }

        fun docId(date: String) = "$DOC_PREFIX:$date"
        fun path(studentId: String, date: String) = "students/$studentId/team/portfolio/activity/${docId(date)}"
        fun msgId(installId: String, logSeq: Long) = "${installId}_$logSeq"
        fun messagePath(studentId: String, msgId: String) = "students/$studentId/$MESSAGES_PATH/$msgId"
        /** A flag's ref, relative to students/{sid}. */
        fun ref(msgId: String) = "$MESSAGES_PATH/$msgId"

        private fun r3(d: Double) = Math.round(d * 1000) / 1000.0

        /** One picture as reported in its message doc: metadata only (no file, no SHA-256, no raw scores). */
        private fun att(a: Any?, logSeq: Long, i: Int): Map<String, Any?> = a.asMap().let { m ->
            val sc = m["scores"].asMap()
            linkedMapOf("type" to m["contentType"], "size" to m["sizeBytes"], "dHash" to m["dHash"],
                "explicit" to r3(sc["porn"].asNum() + sc["hentai"].asNum()), "suggestive" to r3(sc["sexy"].asNum()),
                "action" to m["action"],
                // opaque on-phone id (log record + part index); never a URL, never fetched
                "ref" to "mms-part:$logSeq.$i")
        }

        private fun studentMessages(entries: List<SecureLog.Entry>, studentId: String) =
            entries.filter { it.type == "message" && it.data["studentId"] == studentId }.sortedByDescending { it.seq }

        private fun statuses(entries: List<SecureLog.Entry>): Map<String, String> {
            val statusOf = HashMap<String, String>()
            for (e in entries) if (e.type == "message_status") {
                val u = e.data["providerUri"] as? String ?: continue
                statusOf[u] = e.data["status"] as? String ?: continue
            }
            return statusOf
        }

        private fun statusOf(e: SecureLog.Entry, st: Map<String, String>) =
            (e.data["providerUri"] as? String)?.let { st[it] } ?: e.data["status"] as? String

        /** Flags for one message: emergency text, and one per distinct picture action (hidden / send_blocked / reported). */
        private fun flagsOf(e: SecureLog.Entry, id: String): List<Map<String, Any?>> {
            val at = Instant.ofEpochMilli(e.ts).toString()
            val out = ArrayList<Map<String, Any?>>()
            if (e.data["emergency"] == true) out += linkedMapOf("msgId" to id, "at" to at, "kind" to "text", "why" to "emergency", "ref" to ref(id))
            (e.data["attachments"] as? List<*>).orEmpty().mapNotNull { it.asMap()["action"] as? String }.distinct()
                .filter { it in setOf("hidden", "send_blocked", "reported") }
                .forEach { out += linkedMapOf("msgId" to id, "at" to at, "kind" to "picture", "why" to it, "ref" to ref(id)) }
            return out
        }

        /**
         * One install's day row entry for [studentId]: full-day metrics and flags (newest first, max [MAX_FLAGS]), or null
         * when the child had no messages that day. No names, numbers or text.
         */
        fun buildEntry(entries: List<SecureLog.Entry>, studentId: String, appVersion: String, installId: String = "",
                       hides: Map<String, Long> = emptyMap()): Map<String, Any?>? {
            val st = statuses(entries)
            val msgs = studentMessages(entries, studentId)
            if (msgs.isEmpty()) return null
            var received = 0L; var sent = 0L; var sms = 0L; var mms = 0L; var failed = 0L; var blocked = 0L
            var hidden = 0L; var reported = 0L; var emergency = 0L; var deleted = 0L
            val flags = ArrayList<Map<String, Any?>>()
            for (e in msgs) {
                val d = e.data
                val status = statusOf(e, st)
                if (d["direction"] == "in") received++ else sent++
                if (d["transport"] == "mms") mms++ else sms++
                if (status == "failed") failed++
                if (status == "send_blocked") blocked++
                if (d["emergency"] == true) emergency++
                if (providerKey(d["providerUri"] as? String) in hides) deleted++
                for (a in (d["attachments"] as? List<*>).orEmpty()) when (a.asMap()["action"]) { "hidden", "send_blocked" -> hidden++; "reported" -> reported++ }
                flags += flagsOf(e, msgId(installId, e.seq))
            }
            return linkedMapOf(
                "platform" to "android",
                "appVersion" to appVersion,
                "metrics" to linkedMapOf(
                    "messages" to (received + sent), "received" to received, "sent" to sent, "sms" to sms, "mms" to mms,
                    "failed" to failed, "blocked" to blocked, "hidden" to hidden, "reported" to reported,
                    "flagged" to flags.size.toLong(), "emergency" to emergency,
                ).apply { if (deleted > 0) put("deletedByChild", deleted) }, // messages the child deleted from the screen (a count only)
                "flags" to flags.take(MAX_FLAGS),
            )
        }

        /** The child's message docs for [date], msgId -> doc (newest first). message_status entries give the latest status. */
        fun buildMessages(entries: List<SecureLog.Entry>, studentId: String, date: String, installId: String,
                          nameOf: (String) -> String? = { null }, hides: Map<String, Long> = emptyMap()): LinkedHashMap<String, Map<String, Any?>> {
            val st = statuses(entries)
            val out = LinkedHashMap<String, Map<String, Any?>>()
            for (e in studentMessages(entries, studentId)) {
                val d = e.data
                val dirIn = d["direction"] == "in"
                val to = (d["to"] as? List<*>).orEmpty().mapNotNull { (it as? String)?.takeIf { s -> s.isNotEmpty() } }
                val number = (if (dirIn) d["from"] as? String else to.firstOrNull()).orEmpty()
                val others = if (dirIn) to.filter { it != number } else to.drop(1)
                val name = safe(nameOf(number)?.trim()?.takeIf { it.isNotEmpty() })
                val text = safe(d["body"] as? String)
                val id = msgId(installId, e.seq)
                out[id] = linkedMapOf(
                    "v" to 1L, "studentId" to studentId, "date" to date, "at" to Instant.ofEpochMilli(e.ts).toString(),
                    "installId" to installId, "logSeq" to e.seq,
                    "dir" to (if (dirIn) "in" else "out"),
                    "contact" to linkedMapOf("name" to name, "number" to number), "others" to others,
                    "text" to text?.let { cutChars(it, MAX_TEXT_CHARS) }, "textTruncated" to ((text?.length ?: 0) > MAX_TEXT_CHARS),
                    "codesRedacted" to (d["codesRedacted"] == true),
                    "status" to statusOf(e, st), "emergency" to (d["emergency"] == true),
                    "attachments" to (d["attachments"] as? List<*>).orEmpty().mapIndexed { i, a -> att(a, e.seq, i) },
                ).apply { hides[providerKey(d["providerUri"] as? String)]?.let { put("hiddenAt", Instant.ofEpochMilli(it).toString()) } }
            }
            return out
        }

        fun toWire(installId: String, at: Instant, entry: Map<String, Any?>, messages: List<Map<String, Any?>> = emptyList()): String =
            Json.encode(linkedMapOf("at" to at.toString(), "installId" to installId, "entry" to entry, "messages" to messages))
    }

    private fun loadState(): MutableMap<String, MutableMap<String, Any?>> = try {
        Json.parseObject(stateFile.readText()).mapValues { it.value.asMap().toMutableMap() }.toMutableMap()
    } catch (e: Exception) { mutableMapOf() }

    private fun saveState(s: Map<String, Map<String, Any?>>) {
        stateFile.parentFile?.mkdirs()
        val keep = s.entries.sortedBy { it.key.substringAfter('|') }.takeLast(200).associate { it.key to it.value }
        val tmp = File(stateFile.path + ".tmp"); tmp.writeText(Json.encode(keep)); tmp.renameTo(stateFile)
    }

    @Suppress("UNCHECKED_CAST")
    private fun hashes(st: Map<String, Any?>?, k: String): Map<String, String> =
        (st?.get(k) as? Map<String, Any?>).orEmpty().mapNotNull { (id, h) -> (h as? String)?.let { id to it } }.toMap()

    /** The calls to make now, in order (a day's calls are consecutive), skipping what was already accepted, denied or held. */
    fun pending(): List<Call> {
        val state = loadState()
        val t = now()
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(t), zone)
        val out = mutableListOf<Call>()
        val days = (0 until lookbackDays).associate { today.minusDays(it.toLong()).toString() to log.readSegment(today.minusDays(it.toLong()).toString()) }
        // Deletions by the child (first time per message), from any day in the lookback: a message from an earlier day can be deleted today.
        val hides = HashMap<String, Long>()
        for (e in days.values.flatten().sortedBy { it.seq }) if (e.type == "message_hidden") (e.data["key"] as? String)?.let { hides.putIfAbsent(it, e.ts) }
        for ((date, entries) in days) {
            val students = entries.filter { it.type == "message" }
                .mapNotNull { (it.data["studentId"] as? String)?.takeIf { s -> s.isNotEmpty() } }.toSortedSet()
            for (sid in students) {
                val key = "$sid|$date"
                val st = state[key]
                if (st?.get("denied") == true) continue
                val entry = buildEntry(entries, sid, appVersion, installId, hides) ?: continue
                val entryHash = Signing.sha256(Json.encode(entry))
                val docs = buildMessages(entries, sid, date, installId, nameOf, hides)
                val acked = hashes(st, "msgs")
                val held = hashes(st, "held")
                val heldAt = st?.get("heldAt").asNum().toLong()
                val retryHeld = t - heldAt >= NOT_CREATOR_RETRY_MS
                val todo = docs.entries.filter { (id, doc) ->
                    val h = Signing.sha256(Json.encode(doc))
                    acked[id] != h && (held[id] != h || retryHeld)
                }.map { Triple(it.key, Signing.sha256(Json.encode(it.value)), it.value) }
                if (todo.isEmpty() && st?.get("entry") == entryHash) continue
                val sig = Signing.sha256(entryHash + todo.joinToString { it.first + it.second })
                if (st?.get("sig") == sig && st["attempts"].asNum() >= MAX_ATTEMPTS) continue
                val newest = entries.filter { it.type == "message" && it.data["studentId"] == sid }.maxOf { it.ts }
                val at = Instant.ofEpochMilli(newest)
                val base = utf8(toWire(installId, at, entry))
                // chunks of <= MAX_MESSAGES docs and ~MAX_WIRE_BYTES; always at least one call (the day row)
                var chunk = ArrayList<Triple<String, String, Map<String, Any?>>>(); var size = base
                fun emit() {
                    out += Call(key, entryHash, sig, toWire(installId, at, entry, chunk.map { it.third }), chunk.associate { it.first to it.second })
                    chunk = ArrayList(); size = base
                }
                for (m in todo) {
                    val b = utf8(Json.encode(m.third)) + 1
                    if (chunk.isNotEmpty() && (chunk.size >= MAX_MESSAGES || size + b > MAX_WIRE_BYTES)) emit()
                    chunk += m; size += b
                }
                emit()
            }
        }
        return out
    }

    @Synchronized
    fun flush(): Result {
        val todo = pending()
        if (todo.isEmpty()) return Result(0, 0, 0, 0)
        if (!(try { available() } catch (e: Exception) { false })) return Result(0, 0, 0, todo.size, offline = true)
        val state = loadState()
        var up = 0; var failed = 0; var denied = 0; var heldN = 0
        val stopped = HashSet<String>()
        for (c in todo) {
            if (c.key in stopped) continue
            val (sid, date) = c.key.split('|')
            val st = state.getOrPut(c.key) { mutableMapOf() }
            val r = try { send(sid, date, c.wire) } catch (e: Exception) { Ack(false, false, "ipc") }
            st["reason"] = r.reason; st["at"] = now()
            when {
                r.ok -> {
                    up++
                    st["entry"] = c.entryHash; st["attempts"] = 0L
                    st["msgs"] = hashes(st, "msgs") + c.msgIds
                    st["held"] = hashes(st, "held") - c.msgIds.keys
                }
                r.notCreator -> {
                    // Day row written; the details are held (this call's and the rest of the day's) and retried once a day.
                    st["entry"] = c.entryHash; st["attempts"] = 0L
                    val rest = todo.filter { it.key == c.key }.dropWhile { it !== c }.flatMap { it.msgIds.entries }.associate { it.key to it.value }
                    st["held"] = hashes(st, "held") + rest; st["heldAt"] = now()
                    heldN += rest.size
                    stopped += c.key
                }
                r.denied -> { denied++; st["denied"] = true; stopped += c.key }
                else -> {
                    failed++
                    st["attempts"] = if (st["sig"] == c.sig) st["attempts"].asNum().toLong() + 1 else 1L
                    stopped += c.key
                }
            }
            st["sig"] = c.sig
        }
        saveState(state)
        return Result(up, failed, denied, failed, held = heldN)
    }
}
