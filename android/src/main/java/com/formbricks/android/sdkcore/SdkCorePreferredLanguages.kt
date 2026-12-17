package com.formbricks.android.sdkcore

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import java.util.Locale

/**
 * The respondent's languages for `start.preferredLanguages`, most preferred first: the app's own
 * language (the per-app language), then the device's list. SDK Core uses them only for surveys
 * set to "Use the respondent's language by default".
 */
internal object SdkCorePreferredLanguages {
    fun read(context: Context): List<String> = fromSources({ appLocales(context) }, ::deviceLocales)

    /** A source that throws counts as empty, so reading the languages never blocks `start`. */
    fun fromSources(
        appLocales: () -> List<Locale>,
        deviceLocales: () -> List<Locale>
    ): List<String> = merge(
        runCatching(appLocales).getOrDefault(emptyList()),
        runCatching(deviceLocales).getOrDefault(emptyList())
    )

    /**
     * BCP-47 tags in order, empty or "und" tags dropped. Duplicates are found ignoring case, as SDK
     * Core's conformance check does; the first one's text is kept. No fallback is added.
     */
    fun merge(appLocales: List<Locale>, deviceLocales: List<Locale>): List<String> =
        uniqueTags((appLocales + deviceLocales).map { it.toLanguageTag() })

    fun uniqueTags(tags: List<String>): List<String> = tags
        .filter { it.isNotBlank() && !it.equals(UNDETERMINED, ignoreCase = true) }
        .distinctBy { it.lowercase(Locale.ROOT) }

    private fun appLocales(context: Context): List<Locale> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val locales = context.getSystemService(LocaleManager::class.java)?.applicationLocales
            locales?.let { list -> (0 until list.size()).map { list[it] } }.orEmpty()
        } else {
            val locales = AppCompatDelegate.getApplicationLocales()
            (0 until locales.size()).mapNotNull { locales[it] }
        }

    private fun deviceLocales(): List<Locale> {
        val locales = LocaleList.getDefault()
        return (0 until locales.size()).map { locales[it] }
    }

    private const val UNDETERMINED = "und"
}
