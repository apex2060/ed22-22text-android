package org.ed22.text22

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import org.ed22.text22.core.AttachmentInfo
import org.ed22.text22.core.ImageFilter
import org.ed22.text22.core.MessageRecord
import org.ed22.text22.core.Phone
import org.ed22.text22.core.Redactor
import org.ed22.text22.core.Signing

/**
 * Writes every message to the tamper-evident log (which the uploader then sends
 * to Ed22) and checks picture/video attachments on-device.
 */
class Recorder(private val app: Ed22TextApp) {

    fun record(rec: MessageRecord): Long {
        val (body, redacted) = if (app.config.redactCodes) Redactor.redactCodes(rec.body) else rec.body to false
        val emergency = Phone.isEmergency(rec.from) || rec.to.any { Phone.isEmergency(it) }
        // The child using the device when the message is sent/received (studentId only; "" = stays local only).
        KioskLink.current(app)
        val seq = app.log.append("message", rec.copy(
            from = rec.from?.let(Phone::normalize),
            to = rec.to.map(Phone::normalize),
            body = body, codesRedacted = redacted, emergency = emergency,
        ).toMap() + ("studentId" to app.studentId))
        app.uploadSoon()
        // Day hand-off cadence: the 15-minute periodic job, plus right away for a flagged picture or an emergency text.
        if (emergency || rec.attachments.any { it.action != null }) DaySyncWorker.kick(app)
        return seq
    }

    fun status(providerUri: String, status: String, detail: Map<String, Any?> = emptyMap()) {
        app.log.append("message_status", mapOf("providerUri" to providerUri, "status" to status) + detail)
        app.uploadSoon()
    }

    enum class Direction { IN, OUT }

    /**
     * Classifies an attachment on-device and returns its metadata. The bytes are
     * never uploaded. Incoming explicit images are hidden; outgoing ones are blocked.
     */
    fun inspect(contentType: String, data: ByteArray, name: String?, dir: Direction): AttachmentInfo {
        val sha = Signing.sha256(data)
        val bmp = when {
            contentType.startsWith("image/") -> decode(data)
            contentType.startsWith("video/") -> videoFrame(data)
            else -> null
        }
        var info = AttachmentInfo(contentType, data.size, sha, name = name)
        val classifier = app.classifier
        if (bmp != null) {
            try {
                info = info.copy(dHash = dHash(bmp))
                if (classifier != null) {
                    val v = ImageFilter.decide(classifier.classify(bmp), app.config.thresholds)
                    val action = when (v.action) {
                        ImageFilter.Action.BLUR -> when {
                            dir == Direction.OUT && app.config.blockExplicitOutgoing -> "send_blocked"
                            dir == Direction.IN && app.config.hideExplicitIncoming -> "hidden"
                            else -> "reported"
                        }
                        ImageFilter.Action.REPORT -> "reported"
                        ImageFilter.Action.NONE -> null
                    }
                    if (action == "hidden") app.markHidden(sha)
                    info = info.copy(scores = v.scores, action = action)
                }
            } finally { bmp.recycle() }
        }
        return info
    }

    private fun decode(data: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= 448 && o.outHeight / (sample * 2) >= 448) sample *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun videoFrame(data: ByteArray): Bitmap? {
        val f = File.createTempFile("v", ".bin", app.cacheDir)
        return try {
            f.writeBytes(data)
            MediaMetadataRetriever().run {
                try { setDataSource(f.absolutePath); getFrameAtTime(1_000_000) } finally { release() }
            }
        } catch (e: Exception) { null } finally { f.delete() }
    }

    private fun dHash(b: Bitmap): String {
        val small = Bitmap.createScaledBitmap(b, 9, 8, true)
        val px = IntArray(72).also { small.getPixels(it, 0, 9, 0, 0, 9, 8) }
        if (small !== b) small.recycle()
        return ImageFilter.dHash(IntArray(72) { val p = px[it]; (((p shr 16) and 0xff) * 299 + ((p shr 8) and 0xff) * 587 + (p and 0xff) * 114) / 1000 })
    }
}
