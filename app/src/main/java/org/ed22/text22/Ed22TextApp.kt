package org.ed22.text22

import android.app.Application
import android.os.Build
import android.provider.Telephony
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.ed22.text22.core.DailyReporter
import org.ed22.text22.core.DaySync
import org.ed22.text22.core.MessageReports
import org.ed22.text22.core.MessageUploader
import org.ed22.text22.core.ReportConfig
import org.ed22.text22.core.SecureLog

class Ed22TextApp : Application() {
    lateinit var config: AppConfig
        private set
    lateinit var log: SecureLog
        private set
    lateinit var reportCfg: ReportConfig
        private set
    lateinit var daily: DailyReporter
        private set
    lateinit var uploader: MessageUploader
        private set
    lateinit var recorder: Recorder
        private set
    lateinit var daySync: DaySync
        private set
    /** Per log chain random id: the key of this install's entry in the day doc (installs.{installId}). */
    lateinit var installId: String
        private set
    val io = Executors.newSingleThreadExecutor()
    val classifier: NsfwClassifier? by lazy { if (config.imageFilterEnabled) NsfwClassifier.load(this) else null }

    private val prefs by lazy { getSharedPreferences("ed22", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        config = AppConfig.load(this)

        var dir = File(noBackupFilesDir, "ed22-secure-log")
        var key = LogKey.loadOrCreate(dir)
        var keyLost = false
        if (key == null) {
            dir.renameTo(File(noBackupFilesDir, "ed22-secure-log-unreadable-${System.currentTimeMillis()}"))
            dir = File(noBackupFilesDir, "ed22-secure-log")
            key = LogKey.loadOrCreate(dir)!!
            keyLost = true
        }
        log = SecureLog(dir, key, config.retentionDays)
        installId = File(dir, "install-id").let { f ->
            f.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: ("22text-" + java.util.UUID.randomUUID().toString().replace("-", "").take(20)).also { f.writeText(it) }
        }
        if (keyLost) log.append("tamper_detected", mapOf("events" to listOf(mapOf("reason" to "key_lost")), "count" to 1))
        log.append("app_start", mapOf("version" to BuildConfig.VERSION_NAME, "sdk" to Build.VERSION.SDK_INT, "model" to Build.MODEL))

        reportCfg = ReportConfig(
            endpoint = config.endpoint, deviceToken = config.deviceToken, deviceId = config.deviceId,
            schoolId = config.schoolId, studentId = config.studentId, appVersion = BuildConfig.VERSION_NAME,
            keyProtection = LogKey.PROTECTION,
        )
        uploader = MessageUploader(
            log, reportCfg, Http::post,
            getCursor = { prefs.getLong("up_seq", 0) to prefs.getLong("up_ts", 0) },
            setCursor = { s, t -> prefs.edit().putLong("up_seq", s).putLong("up_ts", t).apply() },
        )
        daily = DailyReporter(log, reportCfg, Http::post, { date ->
            MessageReports.dailySummary(reportCfg, log, date, System.currentTimeMillis(), mapOf(
                "isDefaultSmsApp" to isDefaultSmsApp(),
                "imageFilterActive" to (classifier != null),
            ))
        })
        recorder = Recorder(this)
        daySync = DaySync(
            log = log, stateFile = File(noBackupFilesDir, "ed22-day-sync.json"),
            send = { sid, date, wire -> KioskLink.putDay(this, sid, date, wire) },
            available = { KioskLink.refresh(this).signedIn }, installId = installId,
            appVersion = BuildConfig.VERSION_NAME,
            nameOf = { a -> Contacts.name(this, a).takeIf { it != a && it != getString(R.string.unknown_sender) } },
        )
        // Remove stale MMS transfer files (sent/acknowledged PDUs) older than a day.
        io.execute { Sender.mmsDir(this).listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > SecureLog.DAY_MS }?.forEach { it.delete() } }
        checkDefaultRole()
        schedule()
        io.execute { UnreadPush.push(this) }
    }

    /** The child using the device, from the Little Explorer kiosk (managed student_id when there is no kiosk). */
    val studentId: String get() = KioskLink.last.studentId.ifEmpty { config.studentId }

    /** Re-asks the kiosk who is using the device (off the main thread); a new child is logged and the hand-off is kicked. */
    fun refreshChild() {
        val before = studentId
        val s = KioskLink.refresh(this)
        if (studentId != before) {
            log.append("child_selected", mapOf("studentId" to studentId, "from" to "kiosk", "kiosk" to s.linked))
            DaySyncWorker.kick(this)
        }
    }

    /** Managed (MDM) direct reporting with a device_token; off unless IT sets one. The kiosk hand-off is the default. */
    val directReporting: Boolean get() = config.deviceToken.isNotEmpty()

    fun isDefaultSmsApp(): Boolean = Telephony.Sms.getDefaultSmsPackage(this) == packageName

    /** Logs (once per change) whether 22Text is the default SMS app; if not, messages bypass it. */
    fun checkDefaultRole() {
        val now = isDefaultSmsApp()
        val was = prefs.getInt("was_default", -1)
        if (was != (if (now) 1 else 0)) {
            log.append(if (now) "default_sms_granted" else "default_sms_lost", mapOf("defaultPackage" to Telephony.Sms.getDefaultSmsPackage(this)))
            prefs.edit().putInt("was_default", if (now) 1 else 0).apply()
        }
    }

    private val net get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    private fun schedule() {
        val wm = WorkManager.getInstance(this)
        DaySyncWorker.schedule(this)
        if (!directReporting) {
            wm.cancelUniqueWork("ed22-upload"); wm.cancelUniqueWork("ed22-daily"); return
        }
        wm.enqueueUniquePeriodicWork("ed22-upload", ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<MessageUploadWorker>(config.uploadIntervalMin.toLong(), TimeUnit.MINUTES).setConstraints(net).build())
        wm.enqueueUniquePeriodicWork("ed22-daily", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DailyReportWorker>(6, TimeUnit.HOURS).setConstraints(net).build())
        uploadSoon()
    }

    /** Uploads new messages shortly after they're logged (batched by a short delay). */
    fun uploadSoon() {
        if (!directReporting) return // kiosk hand-off: DaySyncWorker every 15 minutes (+ right away on a flag, see Recorder)
        WorkManager.getInstance(this).enqueueUniqueWork("ed22-upload-now", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<MessageUploadWorker>().setConstraints(net).setInitialDelay(10, TimeUnit.SECONDS).build())
    }

    fun isHidden(sha256: String) = prefs.getStringSet("hidden", emptySet())!!.contains(sha256)
    fun markHidden(sha256: String) {
        val s = HashSet(prefs.getStringSet("hidden", emptySet())!!); s += sha256
        prefs.edit().putStringSet("hidden", s).apply()
    }

    /**
     * Messages the child deleted from this app's screen ("threadId|key", key = [org.ed22.text22.core.DaySync.providerKey]).
     * Display only: the system SMS/MMS store, the local log and the parent records keep every message.
     */
    fun hiddenIn(threadId: Long): Set<String> =
        prefs.getStringSet("hidden_msgs", emptySet())!!.filter { it.substringBefore('|') == "$threadId" }.map { it.substringAfter('|') }.toSet()

    /** Hides one message and logs it (type message_hidden) so the next day hand-off reports it. Call off the main thread. */
    fun hideMessage(threadId: Long, key: String, providerUri: String) {
        val s = HashSet(prefs.getStringSet("hidden_msgs", emptySet())!!); s += "$threadId|$key"
        prefs.edit().putStringSet("hidden_msgs", s).apply()
        log.append("message_hidden", mapOf("key" to key, "providerUri" to providerUri, "studentId" to studentId))
        DaySyncWorker.kick(this)
    }
}
