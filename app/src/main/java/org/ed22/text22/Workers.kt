package org.ed22.text22

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

object Http {
    fun post(url: String, headers: Map<String, String>, body: String): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 60_000; c.doOutput = true
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }
            return code
        } finally { c.disconnect() }
    }
}

/** Hands queued per-child days to the Little Explorer kiosk, which writes them. Unacknowledged days stay queued. */
class DaySyncWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        val app = applicationContext as Ed22TextApp
        app.refreshChild()
        if (!KioskLink.last.signedIn) return Result.success() // stays queued in the log until the kiosk is there and signed in
        val r = app.daySync.flush()
        if (r.uploaded + r.failed + r.denied + r.held > 0)
            app.log.append("day_handoff", mapOf("uploaded" to r.uploaded, "failed" to r.failed, "denied" to r.denied, "queued" to r.queued, "held" to r.held))
        // held (denied not_creator): the day row is in; the message docs wait for the daily retry, no WorkManager retry loop
        return if (r.offline || r.failed > 0) Result.retry() else Result.success()
    }

    companion object {
        // No network constraint: the hand-off is on-device IPC; the kiosk does the network part.
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "ed22-day-sync", androidx.work.ExistingPeriodicWorkPolicy.UPDATE,
                androidx.work.PeriodicWorkRequestBuilder<DaySyncWorker>(15, TimeUnit.MINUTES).build(),
            )
        }
        /** Right away (a flagged picture, an emergency text, or a new child); otherwise the periodic job carries the day. */
        fun kick(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "ed22-day-sync-now", androidx.work.ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<DaySyncWorker>()
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS).build(),
            )
        }
    }
}

/** Managed (MDM device_token) only: uploads every new message (text and metadata) to the Ed22 endpoint. */
class MessageUploadWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result = if ((applicationContext as Ed22TextApp).uploader.run()) Result.success() else Result.retry()
}

/** Sends the daily summary for each completed day. */
class DailyReportWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        val app = applicationContext as Ed22TextApp
        app.checkDefaultRole()
        return if (app.daily.runDue()) Result.success() else Result.retry()
    }
}

/** Downloads an MMS from the carrier's MMSC; the result arrives at MmsDownloadedReceiver. */
class MmsDownloadWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        val loc = inputData.getString("loc") ?: return Result.failure()
        val tid = inputData.getString("tid") ?: loc
        val subId = inputData.getInt("subId", -1)
        val attempt = inputData.getInt("attempt", 0)
        val file = File(Sender.mmsDir(applicationContext), "dl-${tid.hashCode()}-$attempt.pdu")
        val pi = PendingIntent.getBroadcast(applicationContext, (tid.hashCode() * 31 + attempt),
            Intent(applicationContext, MmsDownloadedReceiver::class.java)
                .putExtra("file", file.absolutePath).putExtra("loc", loc).putExtra("tid", tid)
                .putExtra("subId", subId).putExtra("attempt", attempt),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        return try {
            Sender.smsManager(applicationContext, subId).downloadMultimediaMessage(applicationContext, loc, Sender.mmsFileUri(applicationContext, file), null, pi)
            Result.success()
        } catch (e: Exception) { Result.retry() }
    }

    companion object {
        fun enqueue(ctx: Context, loc: String, tid: String, subId: Int, attempt: Int) {
            val b = OneTimeWorkRequestBuilder<MmsDownloadWorker>()
                .setInputData(workDataOf("loc" to loc, "tid" to tid, "subId" to subId, "attempt" to attempt))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            // MMS is fetched over the mobile network, which Android brings up itself, so the
            // first attempt has no network constraint (Wi-Fi-only state must not block it).
            if (attempt > 0) b.setInitialDelay(30L shl attempt, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            WorkManager.getInstance(ctx).enqueue(b.build())
        }
    }
}
