package org.ed22.text22.core

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Append-only, encrypted, hash-chained activity log (same design as 22Web desktop).
 *
 *  - No delete/edit API. The only removal is rolling retention of whole days.
 *  - Each entry is AES-256-GCM encrypted.
 *  - Each entry's HMAC covers the previous entry's HMAC, forming a chain, so
 *    edits, insertions, reordering and deletions are detected on startup.
 *  - A signed head detects truncation; a signed anchor marks where the chain
 *    resumes after retention pruning.
 *
 * Files: seg-YYYY-MM-DD.jsonl, head.json, anchor.json
 */
class SecureLog(
    private val dir: File,
    masterKey: ByteArray,
    val retentionDays: Int = 183,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    data class Entry(val seq: Long, val ts: Long, val type: String, val data: Map<String, Any?>)
    data class Head(val seq: Long, val h: String, val ts: Long, val segment: String?)

    private val encKey: ByteArray
    private val macKey: ByteArray
    private val rng = SecureRandom()
    private val headFile = File(dir, "head.json")
    private val anchorFile = File(dir, "anchor.json")

    val tamperEvents = mutableListOf<Map<String, Any?>>()
    var warnings = 0
        private set
    private var anchor: MutableMap<String, Any?> = mutableMapOf()
    lateinit var head: Head
        private set

    init {
        require(masterKey.size >= 32) { "SecureLog requires a 32-byte key" }
        encKey = hkdf(masterKey, "enc")
        macKey = hkdf(masterKey, "mac")
        dir.mkdirs()
        initialize()
    }

    fun localDate(ts: Long): String = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toString()

    // ---------------- crypto helpers ----------------

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    private fun hkdf(ikm: ByteArray, info: String): ByteArray {
        val prk = hmac("ed22-22text".toByteArray(), ikm)
        return hmac(prk, info.toByteArray() + byteArrayOf(1)).copyOf(32)
    }

    private fun mac(s: String): String = hex(hmac(macKey, s.toByteArray()))

    private fun safeEq(a: String?, b: String?): Boolean =
        a != null && b != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun signed(obj: Map<String, Any?>): String {
        val body = Json.encode(obj)
        return Json.encode(mapOf("body" to body, "mac" to mac(body)))
    }

    private sealed class Read { object Missing : Read(); object Invalid : Read(); class Ok(val v: Map<String, Any?>) : Read() }

    private fun readSigned(f: File): Read {
        if (!f.exists()) return Read.Missing
        return try {
            val o = Json.parseObject(f.readText())
            val body = o["body"] as String
            if (!safeEq(o["mac"] as? String, mac(body))) Read.Invalid else Read.Ok(Json.parseObject(body))
        } catch (e: Exception) { Read.Invalid }
    }

    private fun atomicWrite(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun entryMac(e: Map<String, Any?>): String =
        mac("${e["v"]}|${e["seq"]}|${e["ts"]}|${e["seg"]}|${e["prev"]}|${e["iv"]}|${e["ct"]}")

    // ---------------- init / verification ----------------

    private fun initialize() {
        val segs = listSegmentDates()
        val a = readSigned(anchorFile)
        val h = readSigned(headFile)

        if (a is Read.Missing && h is Read.Missing && segs.isEmpty()) {
            anchor = mutableMapOf("logId" to UUID.randomUUID().toString(), "firstSeq" to 1L, "prev" to GENESIS, "createdAt" to now())
            atomicWrite(anchorFile, signed(anchor))
            head = Head(0, GENESIS, 0, null)
            writeHead()
            append("log_created", mapOf("logId" to anchor["logId"]))
            return
        }

        if (a is Read.Ok) anchor = a.v.toMutableMap()
        else {
            tamper(mapOf("reason" to if (a is Read.Missing) "anchor_missing" else "anchor_invalid"))
            anchor = mutableMapOf("logId" to "unknown", "firstSeq" to 1L, "prev" to GENESIS)
        }

        head = verify()

        when (h) {
            is Read.Ok -> {
                val hs = h.v["seq"].asNum().toLong()
                if (hs > head.seq) tamper(mapOf("reason" to "truncated", "expectedSeq" to hs, "foundSeq" to head.seq))
                else if (hs == head.seq && h.v["h"] != head.h) tamper(mapOf("reason" to "head_mismatch", "seq" to hs))
            }
            else -> tamper(mapOf("reason" to if (h is Read.Missing) "head_missing" else "head_invalid"))
        }
        writeHead()
        if (tamperEvents.isNotEmpty()) append("tamper_detected", mapOf("events" to tamperEvents.take(50), "count" to tamperEvents.size))
        prune()
    }

    private fun tamper(evt: Map<String, Any?>) { tamperEvents += evt + ("detectedAt" to now()) }

    /** Walks the whole chain; records tamper events; returns the last entry as head. */
    fun verify(): Head {
        var expectSeq = anchor["firstSeq"].asNum().toLong()
        var prevH = anchor["prev"] as String
        var last = Head(expectSeq - 1, prevH, 0, null)
        for (date in listSegmentDates()) {
            rawLines(date).forEachIndexed { idx, line ->
                val e = try { Json.parseObject(line) } catch (ex: Exception) { warnings++; return@forEachIndexed }
                val seq = e["seq"].asNum().toLong()
                val problems = mutableListOf<String>()
                if (seq != expectSeq) problems += "seq $seq != expected $expectSeq"
                if (e["prev"] != prevH) problems += "prev hash mismatch"
                if (e["seg"] != date) problems += "entry moved between segments"
                if (!safeEq(e["h"] as? String, entryMac(e))) problems += "mac invalid"
                if (problems.isNotEmpty()) tamper(mapOf("reason" to "chain_break", "segment" to date, "line" to idx + 1, "seq" to seq, "problems" to problems))
                prevH = e["h"] as? String ?: prevH
                expectSeq = seq + 1
                last = Head(seq, prevH, e["ts"].asNum().toLong(), date)
            }
        }
        return last
    }

    // ---------------- writing ----------------

    private fun writeHead() = atomicWrite(headFile, signed(mapOf("seq" to head.seq, "h" to head.h, "ts" to head.ts, "segment" to head.segment)))

    private fun segFile(date: String) = File(dir, "seg-$date.jsonl")

    /** The ONLY way data enters the log. */
    @Synchronized
    fun append(type: String, data: Map<String, Any?> = emptyMap()): Long {
        val ts = now()
        var seg = localDate(ts)
        head.segment?.let { if (seg < it) seg = it } // monotonic segments if the clock goes backwards

        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(Json.encode(mapOf("type" to type, "data" to data)).toByteArray())
        val b64 = Base64.getEncoder()
        val e = linkedMapOf<String, Any?>(
            "v" to 1L, "seq" to head.seq + 1, "ts" to ts, "seg" to seg, "prev" to head.h,
            "iv" to b64.encodeToString(iv), "ct" to b64.encodeToString(ct),
        )
        e["h"] = entryMac(e)

        val f = segFile(seg)
        val prefix = if (f.length() > 0 && lastByte(f) != '\n'.code) "\n" else "" // terminate a torn line
        FileOutputStream(f, true).use { it.write((prefix + Json.encode(e) + "\n").toByteArray()); it.fd.sync() }
        head = Head(head.seq + 1, e["h"] as String, ts, seg)
        writeHead()
        return head.seq
    }

    private fun lastByte(f: File): Int = java.io.RandomAccessFile(f, "r").use { it.seek(it.length() - 1); it.read() }

    // ---------------- reading ----------------

    fun listSegmentDates(): List<String> =
        (dir.list() ?: emptyArray()).mapNotNull { SEG_RE.matchEntire(it)?.groupValues?.get(1) }.sorted()

    private fun rawLines(date: String): List<String> {
        val f = segFile(date)
        return if (f.exists()) f.readLines().filter { it.isNotEmpty() } else emptyList()
    }

    fun readSegment(date: String): List<Entry> = rawLines(date).mapNotNull { line ->
        try {
            val e = Json.parseObject(line)
            val raw = Base64.getDecoder().decode(e["ct"] as String)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"), GCMParameterSpec(128, Base64.getDecoder().decode(e["iv"] as String)))
            val pt = Json.parseObject(String(cipher.doFinal(raw)))
            Entry(e["seq"].asNum().toLong(), e["ts"].asNum().toLong(), pt["type"] as String, pt["data"].asMap())
        } catch (ex: Exception) { null }
    }

    fun scan(sinceDate: String? = null, fn: (Entry, String) -> Unit) {
        for (d in listSegmentDates()) if (sinceDate == null || d >= sinceDate) for (e in readSegment(d)) fn(e, d)
    }

    fun segmentDigest(date: String): String? {
        val f = segFile(date)
        return if (f.exists()) hex(MessageDigest.getInstance("SHA-256").digest(f.readBytes())) else null
    }

    // ---------------- retention ----------------

    /** Removes whole days older than retentionDays; the prune is itself recorded. */
    @Synchronized
    fun prune(): List<String> {
        val cutoff = localDate(now() - retentionDays * DAY_MS)
        val old = listSegmentDates().filter { it < cutoff }
        if (old.isEmpty()) return old
        var through: Pair<Long, String>? = null
        for (d in old) for (line in rawLines(d).asReversed()) {
            val e = try { Json.parseObject(line) } catch (ex: Exception) { continue }
            through = e["seq"].asNum().toLong() to (e["h"] as String); break
        }
        through?.let {
            anchor["firstSeq"] = it.first + 1; anchor["prev"] = it.second; anchor["prunedAt"] = now()
            atomicWrite(anchorFile, signed(anchor))
        }
        old.forEach { segFile(it).delete() }
        append("retention_prune", mapOf("segments" to old, "throughSeq" to through?.first, "retentionDays" to retentionDays))
        return old
    }

    fun integrity(): Map<String, Any?> = mapOf(
        "logId" to anchor["logId"],
        "chainOk" to tamperEvents.isEmpty(),
        "tamperEventCount" to tamperEvents.size,
        "tamperEvents" to tamperEvents.take(20),
        "warnings" to warnings,
        "firstSeq" to anchor["firstSeq"],
        "headSeq" to head.seq,
        "headHash" to head.h,
        "oldestSegment" to listSegmentDates().firstOrNull(),
        "retentionDays" to retentionDays,
    )

    companion object {
        const val DAY_MS = 86_400_000L
        val GENESIS = "0".repeat(64)
        private val SEG_RE = Regex("""seg-(\d{4}-\d{2}-\d{2})\.jsonl""")
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}
