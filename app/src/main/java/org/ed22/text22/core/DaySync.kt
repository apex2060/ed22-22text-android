package org.ed22.text22.core

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Hands each child's 22 Text day to the Little Explorer kiosk (generic app bridge), which writes it to
 *
 *   students/{studentId}/team/portfolio/activity/22text:{YYYY-MM-DD}   installs.{installId} = [buildEntry]
 *
 * (see REPORTING-SPEC.md). The kiosk adds the base fields, dedupeKey, source.ref.toolId, and rolls summary +
 * metrics from every install in the doc. One doc per child per local day.
 *
 * Wire (one putDay call): {"at": ISO-8601 of the newest message, "installId": "...", "entry": {...}}
 *
 * The local SecureLog is the source and is never changed. Days are rebuilt from the log on every flush and only
 * re-sent when they changed; a day stays queued (state file) until the kiosk answers ok/queued; denied is
 * recorded and not retried. Messages without a studentId (no kiosk / nobody signed in) stay local only.
 * Maps never use a `seconds` field (Fire.clean on /me would turn those maps into Dates).
 */
class DaySync(
    private val log: SecureLog,
    private val stateFile: File,
    /** Hands one day (wire JSON) to the kiosk. */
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
    /** The kiosk's answer for one day. ok = accepted (written, or queued in the kiosk's Firestore cache). */
    data class Ack(val ok: Boolean, val denied: Boolean = false, val reason: String = "") {
        companion object {
            fun of(result: String?, reason: String? = null): Ack = when (result) {
                "ok", "queued" -> Ack(true, reason = result)
                "denied" -> Ack(false, true, reason ?: "denied")
                else -> Ack(false, false, reason ?: result ?: "no_answer")
            }
        }
    }

    data class Result(val uploaded: Int, val failed: Int, val denied: Int, val queued: Int, val offline: Boolean = false)

    companion object {
        const val PKG = "org.ed22.text22"
        const val TOOL_ID = "app:$PKG"
        const val DOC_PREFIX = "22text"
        const val MAX_MESSAGES = 500
        const val MAX_BODY = 2000
        const val MAX_CONTACTS = 50
        const val MAX_ATTEMPTS = 20
        /** Keep one install's entry well under Firestore's 1 MiB doc limit (the kiosk refuses > 900k chars). */
        const val MAX_WIRE_CHARS = 600_000

        fun docId(date: String) = "$DOC_PREFIX:$date"
        fun path(studentId: String, date: String) = "students/$studentId/team/portfolio/activity/${docId(date)}"

        private fun att(a: Any?): Map<String, Any?> = a.asMap().let { m ->
            linkedMapOf("contentType" to m["contentType"], "sizeBytes" to m["sizeBytes"], "sha256" to m["sha256"],
                "dHash" to m["dHash"], "scores" to m["scores"], "action" to m["action"])
        }

        /**
         * One install's day for [studentId]: metrics, top contacts, contacts and the messages themselves (newest
         * first, text included, attachments as metadata only), or null when the child had no messages that day.
         * message_status entries update the matching message (by providerUri) to its latest status.
         */
        fun buildEntry(entries: List<SecureLog.Entry>, studentId: String, appVersion: String,
                       nameOf: (String) -> String? = { null }): Map<String, Any?>? {
            val statusOf = HashMap<String, String>()
            for (e in entries) if (e.type == "message_status") {
                val u = e.data["providerUri"] as? String ?: continue
                statusOf[u] = e.data["status"] as? String ?: continue
            }
            val msgs = entries.filter { it.type == "message" && it.data["studentId"] == studentId }.sortedByDescending { it.seq }
            if (msgs.isEmpty()) return null
            var received = 0L; var sent = 0L; var sms = 0L; var mms = 0L; var failed = 0L; var blocked = 0L
            var hidden = 0L; var reported = 0L; var emergency = 0L
            val contacts = LinkedHashMap<String, LongArray>() // address -> [received, sent]
            val out = ArrayList<Map<String, Any?>>()
            for (e in msgs) {
                val d = e.data
                val dirIn = d["direction"] == "in"
                val status = (d["providerUri"] as? String)?.let { statusOf[it] } ?: d["status"] as? String
                if (dirIn) received++ else sent++
                if (d["transport"] == "mms") mms++ else sms++
                if (status == "failed") failed++
                if (status == "send_blocked") blocked++
                if (d["emergency"] == true) emergency++
                val atts = (d["attachments"] as? List<*>).orEmpty().map(::att)
                for (a in atts) when (a["action"]) { "hidden", "send_blocked" -> hidden++; "reported" -> reported++ }
                val peers = if (dirIn) listOfNotNull(d["from"] as? String) else (d["to"] as? List<*>).orEmpty().mapNotNull { it as? String }
                peers.filter { it.isNotEmpty() }.forEach { contacts.getOrPut(it) { LongArray(2) }[if (dirIn) 0 else 1]++ }
                if (out.size < MAX_MESSAGES) {
                    val body = d["body"] as? String
                    out += linkedMapOf(
                        "at" to Instant.ofEpochMilli(e.ts).toString(),
                        "logSeq" to e.seq,
                        "direction" to d["direction"], "transport" to d["transport"],
                        "from" to d["from"], "to" to d["to"],
                        "names" to peers.associateWith { nameOf(it) }.filterValues { it != null },
                        "body" to body?.take(MAX_BODY), "bodyTruncated" to ((body?.length ?: 0) > MAX_BODY),
                        "status" to status, "emergency" to (d["emergency"] == true), "codesRedacted" to (d["codesRedacted"] == true),
                        "attachments" to atts,
                    )
                }
            }
            val contactList = contacts.entries.sortedWith(compareByDescending<Map.Entry<String, LongArray>> { it.value[0] + it.value[1] }.thenBy { it.key })
            return linkedMapOf(
                "platform" to "android",
                "appVersion" to appVersion,
                "metrics" to linkedMapOf(
                    "messages" to (received + sent), "received" to received, "sent" to sent, "sms" to sms, "mms" to mms,
                    "failed" to failed, "blocked" to blocked, "hidden" to hidden, "reported" to reported,
                    "flagged" to (hidden + reported), "emergency" to emergency,
                ),
                "top" to contactList.take(MAX_CONTACTS).map { mapOf("label" to (nameOf(it.key) ?: it.key), "n" to it.value[0] + it.value[1]) },
                "contacts" to contactList.take(MAX_CONTACTS).map {
                    linkedMapOf("address" to it.key, "name" to nameOf(it.key), "received" to it.value[0], "sent" to it.value[1])
                },
                "messages" to out,
                "messagesTruncated" to (msgs.size > out.size),
            )
        }

        /** The putDay wire JSON; the message list is cut (oldest first) until it fits [MAX_WIRE_CHARS]. */
        fun toWire(installId: String, at: Instant, entry: Map<String, Any?>): String {
            var e = entry
            while (true) {
                val s = Json.encode(linkedMapOf("at" to at.toString(), "installId" to installId, "entry" to e))
                val msgs = e["messages"] as? List<*> ?: return s
                if (s.length <= MAX_WIRE_CHARS || msgs.isEmpty()) return s
                e = e + mapOf("messages" to msgs.take(msgs.size * 3 / 4), "messagesTruncated" to true)
            }
        }
    }

    private fun loadState(): MutableMap<String, MutableMap<String, Any?>> = try {
        Json.parseObject(stateFile.readText()).mapValues { it.value.asMap().toMutableMap() }.toMutableMap()
    } catch (e: Exception) { mutableMapOf() }

    private fun saveState(s: Map<String, Map<String, Any?>>) {
        stateFile.parentFile?.mkdirs()
        val keep = s.entries.sortedBy { it.key.substringAfter('|') }.takeLast(200).associate { it.key to it.value }
        val tmp = File(stateFile.path + ".tmp"); tmp.writeText(Json.encode(keep)); tmp.renameTo(stateFile)
    }

    /** What would be sent now: ("sid|date", hash, wire), skipping days already sent unchanged or denied. */
    fun pending(): List<Triple<String, String, String>> {
        val state = loadState()
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(now()), zone)
        val out = mutableListOf<Triple<String, String, String>>()
        for (i in 0 until lookbackDays) {
            val date = today.minusDays(i.toLong()).toString()
            val entries = log.readSegment(date)
            val students = entries.filter { it.type == "message" }
                .mapNotNull { (it.data["studentId"] as? String)?.takeIf { s -> s.isNotEmpty() } }.toSortedSet()
            for (sid in students) {
                val entry = buildEntry(entries, sid, appVersion, nameOf) ?: continue
                val newest = entries.filter { it.type == "message" && it.data["studentId"] == sid }.maxOf { it.ts }
                val wire = toWire(installId, Instant.ofEpochMilli(newest), entry)
                val hash = Signing.sha256(wire)
                val st = state["$sid|$date"]
                if (st != null && (st["denied"] == true || (st["ok"] == true && st["hash"] == hash))) continue
                if (st != null && st["hash"] == hash && st["attempts"].asNum() >= MAX_ATTEMPTS) continue
                out += Triple("$sid|$date", hash, wire)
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
        var up = 0; var failed = 0; var denied = 0
        for ((key, hash, wire) in todo) {
            val (sid, date) = key.split('|')
            val prev = state[key]
            val attempts = if (prev?.get("hash") == hash) prev["attempts"].asNum().toLong() + 1 else 1L
            val r = try { send(sid, date, wire) } catch (e: Exception) { Ack(false, false, "ipc") }
            state[key] = mutableMapOf("hash" to hash, "ok" to r.ok, "denied" to r.denied, "attempts" to attempts, "reason" to r.reason, "at" to now())
            when { r.ok -> up++; r.denied -> denied++; else -> failed++ }
        }
        saveState(state)
        return Result(up, failed, denied, failed)
    }
}
