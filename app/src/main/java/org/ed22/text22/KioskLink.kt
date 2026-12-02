package org.ed22.text22

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import java.security.MessageDigest
import org.ed22.text22.core.DaySync

/**
 * The link to the Little Explorer kiosk (org.ed22.kiosk), which is signed in to Ed22 and knows which child is
 * using the device. 22 Text has no sign-in of its own: it asks the kiosk who the child is and hands it each
 * day's messaging activity to write to that child's record.
 *
 * Transport: ContentProvider.call() on the kiosk's generic app bridge [AUTHORITY] (the same bridge any Ed22 app
 * can use; the kiosk keeps a registry of allowed packages + signing certs). Before every call 22 Text checks that
 * the provider belongs to [PKG] and is signed with [KIOSK_CERTS]; the kiosk checks 22 Text the same way.
 */
object KioskLink {
    const val PKG = "org.ed22.kiosk"
    const val AUTHORITY = "org.ed22.kiosk.apps"
    /** SHA-256 of the Little Explorer release signing certificate. */
    val KIOSK_CERTS = setOf("20b1728dc8261dc160f421cb4f22ccc618f507689b8c455cdfd87d80152ec549")
    private val uri = Uri.parse("content://$AUTHORITY")
    private const val STALE_MS = 60_000L

    data class Status(val linked: Boolean, val signedIn: Boolean, val studentId: String, val at: Long = 0)

    @Volatile var last = Status(false, false, "")
        private set

    /** SHA-256 of each signing certificate of [pkg] (lowercase hex), empty when not installed. */
    fun certs(ctx: Context, pkg: String): Set<String> = try {
        val pm = ctx.packageManager
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            if (info == null) emptyArray() else if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION") pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
        }
        sigs.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    } catch (e: Exception) { emptySet() }

    /** The provider exists, belongs to the kiosk, and the kiosk is signed with the pinned certificate. */
    fun verified(ctx: Context): Boolean {
        val info = try { ctx.packageManager.resolveContentProvider(AUTHORITY, 0) } catch (e: Exception) { null } ?: return false
        return info.packageName == PKG && certs(ctx, PKG).any { it in KIOSK_CERTS }
    }

    private fun call(ctx: Context, method: String, extras: Bundle? = null): Bundle? {
        if (!verified(ctx)) return null
        return try { ctx.contentResolver.call(uri, method, null, extras) } catch (e: Exception) { null }
    }

    /** Asks the kiosk who is using the device. Cheap (on-device IPC, no network); call off the main thread. */
    fun refresh(ctx: Context): Status {
        val b = call(ctx, "status")
        val s = if (b == null) Status(false, false, "", System.currentTimeMillis())
        else Status(true, b.getBoolean("signedIn"), if (b.getBoolean("signedIn")) b.getString("studentId").orEmpty() else "", System.currentTimeMillis())
        last = s
        return s
    }

    /** [last], refreshed first when older than a minute (off the main thread). */
    fun current(ctx: Context): Status = if (System.currentTimeMillis() - last.at > STALE_MS) refresh(ctx) else last

    /** Pushes the current unread count (and optional latest sender label, never a body) for the kiosk banner. */
    fun putUnread(ctx: Context, count: Int, sender: String?): Boolean {
        val b = call(ctx, "putUnread", Bundle().apply {
            putInt("count", count)
            if (!sender.isNullOrBlank()) putString("sender", sender)
        }) ?: return false
        return b.getString("result") == "ok"
    }

    /** Hands one day's activity entry to the kiosk. */
    fun putDay(ctx: Context, studentId: String, date: String, wire: String): DaySync.Ack {
        val b = call(ctx, "putDay", Bundle().apply {
            putString("studentId", studentId); putString("date", date); putString("doc", wire)
        }) ?: return DaySync.Ack(false, false, "no_kiosk")
        return DaySync.Ack.of(b.getString("result"), b.getString("reason"))
    }
}
