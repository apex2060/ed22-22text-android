package org.ed22.text22.core

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Device identity and the endpoint everything is reported to. */
data class ReportConfig(
    val endpoint: String,
    val deviceToken: String = "",
    val deviceId: String = "",
    val schoolId: String = "",
    val studentId: String = "",
    val appVersion: String = "",
    val keyProtection: String = "unknown",
)

/** (url, headers, body) -> HTTP status; throws on network failure. */
typealias HttpPost = (String, Map<String, String>, String) -> Int

object Signing {
    fun sha256(b: ByteArray) = SecureLog.hex(MessageDigest.getInstance("SHA-256").digest(b))
    fun sha256(s: String) = sha256(s.toByteArray())
    fun hmac(key: String, s: String) =
        SecureLog.hex(Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key.toByteArray(), "HmacSHA256")); doFinal(s.toByteArray()) })

    fun headers(cfg: ReportConfig, body: String, kind: String): Map<String, String> {
        val h = linkedMapOf(
            "Content-Type" to "application/json",
            "User-Agent" to "22Text-Android/${cfg.appVersion}",
            "X-Ed22-Report-Kind" to kind,
            "X-Ed22-Content-SHA256" to sha256(body),
        )
        if (cfg.deviceToken.isNotEmpty()) {
            h["Authorization"] = "Bearer ${cfg.deviceToken}"
            h["X-Ed22-Signature"] = "sha256=" + hmac(cfg.deviceToken, body)
        }
        return h
    }

    fun device(cfg: ReportConfig) = mapOf(
        "deviceId" to cfg.deviceId.ifEmpty { null }, "schoolId" to cfg.schoolId.ifEmpty { null },
        "studentId" to cfg.studentId.ifEmpty { null }, "app" to "22Text", "appVersion" to cfg.appVersion,
        "platform" to "android",
    )
}

/** Sends each completed, unsent day's summary once (same behaviour as 22Web). */
class DailyReporter(
    private val log: SecureLog,
    private val cfg: ReportConfig,
    private val post: HttpPost,
    private val build: (String) -> Map<String, Any?>,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val lookbackDays: Int = 14,
) {
    private val sent = HashSet<String>()
    private val failedThisSession = HashSet<String>()

    init {
        log.scan(log.localDate(now() - (lookbackDays + 1) * SecureLog.DAY_MS)) { e, _ ->
            if (e.type == "report_sent") (e.data["date"] as? String)?.let { sent += it }
        }
    }

    fun dueDates(): List<String> {
        val today = log.localDate(now())
        val oldest = log.localDate(now() - lookbackDays * SecureLog.DAY_MS)
        return log.listSegmentDates().filter { it < today && it >= oldest && it !in sent }
    }

    @Synchronized
    fun runDue(): Boolean {
        for (d in dueDates()) {
            val body = Json.encode(build(d))
            val ok = try {
                post(cfg.endpoint, Signing.headers(cfg, body, "daily-summary"), body) in 200..299
            } catch (e: Exception) { false }
            if (!ok) {
                if (failedThisSession.add(d)) log.append("report_failed", mapOf("date" to d))
                return false
            }
            log.append("report_sent", mapOf("date" to d, "bytes" to body.length, "sha256" to Signing.sha256(body)))
            sent += d
        }
        return true
    }
}

/**
 * Uploads every logged message to the endpoint in batches, oldest first.
 * The cursor (last uploaded log seq + its timestamp) is persisted by the caller;
 * every successful batch is also recorded in the tamper-evident log.
 */
class MessageUploader(
    private val log: SecureLog,
    private val cfg: ReportConfig,
    private val post: HttpPost,
    private val getCursor: () -> Pair<Long, Long>,
    private val setCursor: (Long, Long) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val batchSize: Int = 200,
    private val lookbackDays: Int = 30,
) {
    companion object { val UPLOADED_TYPES = setOf("message", "message_status") }

    @Synchronized
    fun run(): Boolean {
        val (cursorSeq, cursorTs) = getCursor()
        val since = maxOf(cursorTs, now() - lookbackDays * SecureLog.DAY_MS)
        val pending = mutableListOf<SecureLog.Entry>()
        log.scan(log.localDate(since - SecureLog.DAY_MS)) { e, _ -> if (e.type in UPLOADED_TYPES && e.seq > cursorSeq) pending += e }
        for (chunk in pending.sortedBy { it.seq }.chunked(batchSize)) {
            val body = Json.encode(MessageReports.batch(cfg, chunk, log.integrity(), now()))
            val ok = try {
                post(cfg.endpoint, Signing.headers(cfg, body, "messages"), body) in 200..299
            } catch (e: Exception) { false }
            if (!ok) return false
            val last = chunk.last()
            setCursor(last.seq, last.ts)
            log.append("messages_uploaded", mapOf("throughSeq" to last.seq, "count" to chunk.size, "sha256" to Signing.sha256(body)))
        }
        return true
    }
}

internal fun iso(ts: Long): String = Instant.ofEpochMilli(ts).toString()
internal fun zoneId(): String = ZoneId.systemDefault().id
