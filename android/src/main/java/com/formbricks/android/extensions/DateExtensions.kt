package com.formbricks.android.extensions

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal const val DATE_FORMAT_PATTERN = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"

/**
 * Formats as ISO 8601 UTC for the wire — a machine-facing value, never shown to a user.
 *
 * `Locale.ROOT`, not `Locale.getDefault()`: `SimpleDateFormat` renders digits in the locale's own
 * numbering system, so on a device set to `fa`, `fa-IR`, `ar-EG`, `hi-IN-u-nu-deva` or `ne-NP` the
 * "ISO 8601" string comes out in non-ASCII digits. Nothing downstream accepts those — an Embedded
 * Data `date` field would be flagged `coercion_failed` and stored raw, for those users only.
 */
internal fun Date.dateString(): String {
    val dateFormat = SimpleDateFormat(DATE_FORMAT_PATTERN, Locale.ROOT)
    dateFormat.timeZone = TimeZone.getTimeZone("UTC")
    return dateFormat.format(this)
}
