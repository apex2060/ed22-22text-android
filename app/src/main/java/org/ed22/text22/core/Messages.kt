package org.ed22.text22.core

/** Metadata about one MMS attachment. The file itself is never uploaded. */
data class AttachmentInfo(
    val contentType: String,
    val sizeBytes: Int,
    val sha256: String? = null,
    val dHash: String? = null,
    val scores: Map<String, Double>? = null,
    val action: String? = null, // null | "reported" | "hidden" | "send_blocked"
    val name: String? = null,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "contentType" to contentType, "sizeBytes" to sizeBytes, "sha256" to sha256, "dHash" to dHash,
        "scores" to scores, "action" to action, "name" to name,
    )

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(m: Map<String, Any?>) = AttachmentInfo(
            m["contentType"] as? String ?: "application/octet-stream", m["sizeBytes"].asNum().toInt(),
            m["sha256"] as? String, m["dHash"] as? String, (m["scores"] as? Map<String, Any?>)?.mapValues { it.value.asNum() },
            m["action"] as? String, m["name"] as? String,
        )
    }
}

/** One message as recorded in the log and reported to Ed22. */
data class MessageRecord(
    val direction: String,        // "in" | "out"
    val transport: String,        // "sms" | "mms"
    val from: String?,            // sender (null for outgoing = this device)
    val to: List<String>,         // recipients (for incoming group MMS: the other members)
    val body: String?,
    val sentAt: Long,             // when the message was sent (sender's clock for incoming)
    val subscriptionId: Int? = null,
    val threadId: Long? = null,
    val status: String,           // received | sent | failed | send_blocked | queued
    val attachments: List<AttachmentInfo> = emptyList(),
    val codesRedacted: Boolean = false,
    val emergency: Boolean = false,
    val providerUri: String? = null,
    val subject: String? = null,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "direction" to direction, "transport" to transport, "from" to from, "to" to to, "body" to body,
        "subject" to subject, "sentAt" to sentAt, "subscriptionId" to subscriptionId, "threadId" to threadId,
        "status" to status, "attachments" to attachments.map { it.toMap() }, "codesRedacted" to codesRedacted,
        "emergency" to emergency, "providerUri" to providerUri,
    )
}

object Phone {
    private val EMERGENCY = setOf("911", "112", "999", "000", "988", "933", "08", "110", "119")

    /** Normalises an address for reporting: digits and leading +, or a lowercased email. */
    fun normalize(addr: String?): String {
        if (addr.isNullOrBlank()) return ""
        val a = addr.trim()
        if (a.contains('@')) return a.lowercase()
        val plus = a.startsWith("+")
        val digits = a.filter { it.isDigit() }
        return if (digits.isEmpty()) a else (if (plus) "+" else "") + digits
    }

    fun isEmergency(addr: String?): Boolean = normalize(addr).removePrefix("+") in EMERGENCY

    /** Short codes (3–6 digits) are used by carriers, banks and school alert systems. */
    fun isShortCode(addr: String?): Boolean = normalize(addr).let { !it.startsWith("+") && it.length in 3..6 && it.all(Char::isDigit) }
}

object Redactor {
    private val CUE = Regex("""\b(code|verification|verify|otp|passcode|pass code|one[- ]time|2fa|login|log in|sign[- ]in|security|pin|authenticat\w*)\b""", RegexOption.IGNORE_CASE)
    private val TOKEN = Regex("""(?<![\w-])(?:\d{4,8}|\d{3}[- ]\d{3}|[A-Z0-9]{6,8}(?=\b)(?<=\d[A-Z0-9]{0,7}))(?![\w-])""")

    /**
     * Replaces one-time sign-in codes with [code], so a breach of the report
     * store can't be used to take over students' accounts. Returns (text, redacted?).
     */
    fun redactCodes(body: String?): Pair<String?, Boolean> {
        if (body == null || !CUE.containsMatchIn(body)) return body to false
        var changed = false
        val out = TOKEN.replace(body) { m ->
            if (m.value.any(Char::isDigit)) { changed = true; "[code]" } else m.value
        }
        return out to changed
    }
}

object MessageReports {
    const val BATCH_SCHEMA = "org.ed22.22text.messages/1"
    const val DAILY_SCHEMA = "org.ed22.22text.daily-summary/1"

    fun batch(cfg: ReportConfig, entries: List<SecureLog.Entry>, integrity: Map<String, Any?>, now: Long): Map<String, Any?> = mapOf(
        "schema" to BATCH_SCHEMA,
        "generatedAt" to iso(now),
        "timezone" to zoneId(),
        "device" to Signing.device(cfg),
        "messages" to entries.map { e ->
            val d = e.data
            linkedMapOf<String, Any?>("logSeq" to e.seq, "loggedAt" to iso(e.ts), "type" to e.type) +
                d + mapOf("sentAt" to (d["sentAt"] as? Number)?.toLong()?.let(::iso))
        },
        "integrity" to integrity + mapOf("keyProtection" to cfg.keyProtection),
    )

    fun dailySummary(cfg: ReportConfig, log: SecureLog, date: String, now: Long, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        var inCount = 0; var outCount = 0; var sms = 0; var mms = 0; var failed = 0; var blockedSends = 0
        var hidden = 0; var reported = 0; var emergency = 0
        val contacts = HashMap<String, IntArray>() // address -> [in, out]
        val events = mutableListOf<Map<String, Any?>>()
        var uploadedThrough: Long? = null
        for (e in log.readSegment(date)) {
            when (e.type) {
                "message" -> {
                    val d = e.data
                    val dirIn = d["direction"] == "in"
                    if (dirIn) inCount++ else outCount++
                    if (d["transport"] == "mms") mms++ else sms++
                    if (d["status"] == "failed") failed++
                    if (d["status"] == "send_blocked") blockedSends++
                    if (d["emergency"] == true) emergency++
                    (d["attachments"] as? List<*>).orEmpty().forEach {
                        when (it.asMap()["action"]) { "hidden", "send_blocked" -> hidden++; "reported" -> reported++ }
                    }
                    val peers = if (dirIn) listOfNotNull(d["from"] as? String) else (d["to"] as? List<*>).orEmpty().mapNotNull { it as? String }
                    peers.forEach { p -> contacts.getOrPut(p) { IntArray(2) }[if (dirIn) 0 else 1]++ }
                }
                "message_status" -> if (e.data["status"] == "failed") failed++
                "messages_uploaded" -> uploadedThrough = e.data["throughSeq"].asNum().toLong()
                "app_start", "tamper_detected", "retention_prune", "default_sms_lost", "default_sms_granted", "filter_unavailable" ->
                    events += mapOf("ts" to iso(e.ts), "type" to e.type, "data" to e.data)
            }
        }
        return mapOf(
            "schema" to DAILY_SCHEMA,
            "date" to date,
            "timezone" to zoneId(),
            "generatedAt" to iso(now),
            "device" to Signing.device(cfg),
            "stats" to mapOf(
                "received" to inCount, "sent" to outCount, "sms" to sms, "mms" to mms, "failed" to failed,
                "sendsBlocked" to blockedSends, "imagesHidden" to hidden, "imagesReported" to reported,
                "emergencyMessages" to emergency, "uniqueContacts" to contacts.size,
                "topContacts" to contacts.entries.sortedByDescending { it.value[0] + it.value[1] }.take(25)
                    .map { mapOf("address" to it.key, "received" to it.value[0], "sent" to it.value[1]) },
                "uploadedThroughSeq" to uploadedThrough,
            ),
            "events" to events,
            "integrity" to log.integrity() + mapOf("segmentSha256" to log.segmentDigest(date), "keyProtection" to cfg.keyProtection) + extra,
        )
    }
}
