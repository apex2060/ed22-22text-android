package org.ed22.text22

import android.content.Context
import android.content.RestrictionsManager
import android.os.Bundle
import org.ed22.text22.core.ImageFilter

/** Managed configuration from the MDM (see res/xml/app_restrictions.xml). */
data class AppConfig(
    val endpoint: String,
    val deviceToken: String,
    val deviceId: String,
    val schoolId: String,
    val studentId: String,
    val retentionDays: Int,
    val redactCodes: Boolean,
    val imageFilterEnabled: Boolean,
    val hideExplicitIncoming: Boolean,
    val blockExplicitOutgoing: Boolean,
    val thresholds: ImageFilter.Thresholds,
    val uploadIntervalMin: Int,
    val maxMmsBytesOverride: Int,
) {
    companion object {
        fun load(ctx: Context): AppConfig {
            val b: Bundle = try {
                ctx.getSystemService(RestrictionsManager::class.java)?.applicationRestrictions ?: Bundle()
            } catch (e: Exception) { Bundle() }
            fun str(k: String, d: String) = b.getString(k)?.trim()?.takeIf { it.isNotEmpty() } ?: d
            fun bool(k: String, d: Boolean) = if (b.containsKey(k)) b.getBoolean(k) else d
            fun int(k: String, d: Int) = if (b.containsKey(k)) b.getInt(k) else d
            fun dbl(k: String, d: Double) = b.getString(k)?.toDoubleOrNull() ?: d
            return AppConfig(
                endpoint = str("report_endpoint", "https://us.ed22.org/project/me/cloud/security"),
                deviceToken = str("device_token", ""),
                deviceId = str("device_id", ""),
                schoolId = str("school_id", ""),
                studentId = str("student_id", ""),
                retentionDays = int("retention_days", 183).coerceAtLeast(1),
                redactCodes = bool("redact_codes", true),
                imageFilterEnabled = bool("image_filter_enabled", true),
                hideExplicitIncoming = bool("hide_explicit_incoming", true),
                blockExplicitOutgoing = bool("block_explicit_outgoing", true),
                thresholds = ImageFilter.Thresholds(
                    blur = dbl("filter_blur_threshold", 0.80),
                    report = dbl("filter_report_threshold", 0.50),
                    suggestive = dbl("filter_suggestive_threshold", 0.85),
                ),
                uploadIntervalMin = int("upload_interval_min", 15).coerceAtLeast(15),
                maxMmsBytesOverride = int("max_mms_bytes", 0),
            )
        }
    }
}
