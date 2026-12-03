package com.formbricks.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.annotation.Keep
import androidx.fragment.app.FragmentManager
import com.formbricks.android.extensions.dateString
import com.formbricks.android.helper.Appearance
import com.formbricks.android.helper.FormbricksAppearance
import com.formbricks.android.helper.FormbricksConfig
import com.formbricks.android.logger.Logger
import com.formbricks.android.model.embeddeddata.EmbeddedDataValue
import com.formbricks.android.model.error.SDKError
import com.formbricks.android.model.user.AttributeValue
import com.formbricks.android.sdkcore.BundledSdkCore
import com.formbricks.android.sdkcore.OkHttpSdkCoreTransport
import com.formbricks.android.sdkcore.OldSdkMigration
import com.formbricks.android.sdkcore.SdkCoreCommandResult
import com.formbricks.android.sdkcore.SdkCoreCopyStore
import com.formbricks.android.sdkcore.SdkCoreEngines
import com.formbricks.android.sdkcore.SdkCoreErrorMapping
import com.formbricks.android.sdkcore.SdkCoreLoader
import com.formbricks.android.sdkcore.SdkCoreLogLevel
import com.formbricks.android.sdkcore.SdkCoreShell
import com.formbricks.android.sdkcore.SharedPreferencesSdkCoreStorage
import com.formbricks.android.webview.FragmentSurveyPresenter
import java.lang.RuntimeException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Keep
// The SDK's public API: every entry point a host app calls is a function on this object.
//
// Every method hands its call to SDK Core, which runs in a JavaScript engine inside SdkCoreShell
// and decides which survey shows; this object only converts native types, keeps the
// FragmentManager surveys show in, and maps SDK Core's errors onto the existing error types, which
// it logs.
@Suppress("TooManyFunctions")
public object Formbricks {
    internal lateinit var applicationContext: Context

    internal lateinit var workspaceId: String
    internal lateinit var appUrl: String
    internal var language: String = "default"
    internal var loggingEnabled: Boolean = true
    private var fragmentManager: FragmentManager? = null
    internal var isInitialized = false

    /** Backward-compatible alias for [workspaceId]. */
    @Deprecated(
        message = "Use workspaceId instead. environmentId will be removed in a future version.",
        replaceWith = ReplaceWith("workspaceId")
    )
    internal var environmentId: String
        get() = workspaceId
        set(value) {
            workspaceId = value
        }

    /**
     * Initializes the Formbricks SDK with the given [Context] config [FormbricksConfig].
     * This method is mandatory to be called, and should be only once per application lifecycle.
     * To show a survey, the SDK needs a [FragmentManager] instance.
     *
     * ```
     * class MainActivity : FragmentActivity() {
     *
     *     override fun onCreate() {
     *         super.onCreate()
     *         val config = FormbricksConfig.Builder("http://localhost:3000","my_workspace_id")
     *             .setLoggingEnabled(true)
     *             .setFragmentManager(supportFragmentManager)
     *            .build())
     *         Formbricks.setup(this, config.build())
     *     }
     * }
     * ```
     *
     */
    public fun setup(context: Context, config: FormbricksConfig, forceRefresh: Boolean = false) {
        // Local state, not part of the SDK config, and must be in place before the first survey
        // renders, so it is applied ahead of everything else, even on a repeat setup.
        config.appearance?.let { Appearance.set(it) }

        // A copy of SDK Core that failed to start is retried by the next setup, forced or not.
        if (isInitialized && !forceRefresh && shell.currentState != SdkCoreShell.State.BROKEN) {
            val error = SDKError.sdkIsAlreadyInitialized
            Logger.e(error)
            return
        }

        // Validate HTTPS URL
        if (!config.appUrl.startsWith("https://", ignoreCase = true)) {
            val error =
                RuntimeException(
                    "Only HTTPS URLs are allowed for security reasons. HTTP URLs are not " +
                        "permitted. Provided URL: ${config.appUrl}"
                )
            Logger.e(error)
            return
        }

        applicationContext = context.applicationContext

        appUrl = config.appUrl
        workspaceId = config.workspaceId
        loggingEnabled = config.loggingEnabled
        fragmentManager = config.fragmentManager

        if (config.usedDeprecatedEnvironmentId) {
            Logger.w(
                "environmentId is deprecated and will be removed in a future version. Please use workspaceId instead."
            )
        }

        shell.start(appUrl, loggingEnabled)
        send(
            "setup",
            buildJsonObject {
                put("appUrl", config.appUrl)
                put("workspaceId", config.workspaceId)
                if (forceRefresh) put("force", true)
                config.appearance?.let { put("appearance", it.value) }
            }
        )
        config.userId?.let { send("setUserId", buildJsonObject { put("userId", it) }) }
        config.attributes?.takeIf { it.isNotEmpty() }?.let { sendAttributes(it) }
        config.attributes?.get("language")?.stringValue?.let { language = it }

        isInitialized = true
    }

    /**
     * Sets the user id for the current user with the given [String].
     *
     * - If the same userId is already set, this is a no-op.
     * - If a different userId is already set, the previous user state is cleaned up first
     *   before setting the new userId.
     *
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setUserId("my_user_id")
     * ```
     *
     */
    public fun setUserId(userId: String) {
        if (!requireInitialized()) return
        // SDK Core skips the same id, and logs out first (Embedded Data included) for a different
        // one, so the previous user's context never rides onto the next user's responses.
        send("setUserId", buildJsonObject { put("userId", userId) })
    }

    /**
     * Adds a string attribute for the current user.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setAttribute("John", "name")
     * ```
     *
     */
    public fun setAttribute(attribute: String, key: String) {
        setAttributes(mapOf(key to AttributeValue.string(attribute)))
    }

    /**
     * Adds a numeric attribute for the current user.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setAttribute(42.0, "age")
     * ```
     *
     */
    public fun setAttribute(attribute: Double, key: String) {
        setAttributes(mapOf(key to AttributeValue.number(attribute)))
    }

    /**
     * Adds an integer attribute for the current user.
     * The value is converted to a [Double] internally.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setAttribute(42, "age")
     * ```
     *
     */
    public fun setAttribute(attribute: Int, key: String) {
        setAttribute(attribute.toDouble(), key)
    }

    /**
     * Adds a date attribute for the current user.
     * The date is converted to an ISO 8601 string. The backend will detect the format and treat it as a date type.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setAttribute(Date(), "signupDate")
     * ```
     *
     */
    public fun setAttribute(attribute: Date, key: String) {
        val iso8601Format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        setAttributes(mapOf(key to AttributeValue.string(iso8601Format.format(attribute))))
    }

    /**
     * Sets the user attributes for the current user.
     *
     * Attribute types are determined by the value:
     * - String values -> string attribute
     * - Number values -> number attribute
     * - Use ISO 8601 date strings for date attributes
     *
     * On first write to a new attribute, the type is set based on the value type.
     * On subsequent writes, the value must match the existing attribute type.
     *
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setAttributes(mapOf(
     *     "name" to AttributeValue.string("John"),
     *     "age" to AttributeValue.number(30.0),
     *     "score" to AttributeValue.number(9.5)
     * ))
     * ```
     *
     */
    public fun setAttributes(attributes: Map<String, AttributeValue>) {
        if (!requireInitialized()) return
        sendAttributes(attributes)
    }

    /**
     * Sets the language for the current user with the given [String].
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setLanguage("de")
     * ```
     *
     */
    public fun setLanguage(language: String) {
        if (!requireInitialized()) return
        Formbricks.language = language
        send("setLanguage", buildJsonObject { put("language", language) })
    }

    /**
     * Sets how surveys render: [FormbricksAppearance.LIGHT] (default), [FormbricksAppearance.DARK],
     * or [FormbricksAppearance.SYSTEM] to follow the app's own night mode, not the phone's.
     *
     * Works before or after [setup], and switches an open survey in place without losing answers.
     * Kept across [logout], forgotten when the app restarts, and never sent to the server.
     *
     * ```
     * Formbricks.setAppearance(FormbricksAppearance.DARK)
     * ```
     */
    public fun setAppearance(appearance: FormbricksAppearance) {
        Appearance.set(appearance)
        sendAppearance()
    }

    /**
     * String overload of [setAppearance] ("light", "dark" or "system"). An unknown value is logged
     * and falls back to light.
     */
    public fun setAppearance(appearance: String) {
        Appearance.set(appearance)
        sendAppearance()
    }

    /**
     * Tracks an action with the given [String]. The SDK will process the action and it will
     * present the survey if any of them can be triggered.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.track("button_clicked")
     * ```
     *
     */
    public fun track(action: String) {
        if (!requireInitialized()) return

        if (!isInternetAvailable()) {
            val error = SDKError.connectionIsNotAvailable
            Logger.e(error)
            return
        }

        send("track", buildJsonObject { put("code", action) })
    }

    /**
     * Logs out the current user. This will clear the user attributes and the user id.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.logout()
     * ```
     *
     */
    public fun logout() {
        if (!requireInitialized()) return
        // SDK Core clears Embedded Data with the user, so the next user never gets the last one's.
        send("logout")
    }

    /**
     * Attaches Embedded Data to future responses without tying it to a trigger.
     *
     * Merges into an in-memory bag - last write wins per key, and an explicit `null` removes a key.
     * Values land only on the survey's declared *ingested* fields; anything else is dropped and
     * logged by the survey renderer, never fatal.
     *
     * Deliberately callable **before** [setup], unlike the methods above: a host that pushes context
     * at launch must not have that value silently dropped because initialization had not finished.
     * The bag is pure memory - nothing here needs the SDK to be running.
     *
     * The bag is snapshotted when a survey is displayed and frozen for its lifetime, so a value set
     * while a survey is on screen reaches the *next* response, not that one. It is never persisted:
     * a cold app start begins empty and the host re-pushes.
     *
     * ```kotlin
     * Formbricks.setEmbeddedData(mapOf(
     *     "plan" to EmbeddedDataValue.string("pro"),
     *     "seats" to EmbeddedDataValue.number(25.0),
     *     "screen" to null,   // removes the key
     * ))
     * ```
     */
    public fun setEmbeddedData(data: Map<String, EmbeddedDataValue?>) {
        val bridged = mutableMapOf<String, JsonElement>()
        for ((key, value) in data) {
            val json = embeddedDataJson(value)
            if (json == null) {
                // Refused rather than sent: JSON has no NaN or infinity, and one bad value must
                // cost the field, not the call. Never fatal, always logged.
                Logger.w("setEmbeddedData: \"$key\" is not a finite number - the key was skipped")
                continue
            }
            bridged[key] = json
        }
        send("setEmbeddedData", buildJsonObject { put("data", JsonObject(bridged)) })
    }

    /**
     * Removes one Embedded Data key. A key that was never set is a no-op.
     *
     * The single-key and clear-everything forms are separate overloads on purpose: a `String` that
     * cannot be null means a host reading the key from its own state cannot accidentally wipe the
     * whole bag.
     *
     * ```kotlin
     * Formbricks.clearEmbeddedData("plan")
     * ```
     */
    public fun clearEmbeddedData(key: String) {
        send("clearEmbeddedData", buildJsonObject { put("key", key) })
    }

    /**
     * Clears the whole Embedded Data bag - logout, or a hard context switch.
     *
     * ```kotlin
     * Formbricks.clearEmbeddedData()
     * ```
     */
    public fun clearEmbeddedData() {
        send("clearEmbeddedData")
    }

    /**
     * Sets the [FragmentManager] instance. The SDK always needs the actual [FragmentManager] to
     * display surveys, so make sure you update it whenever it changes.
     * The SDK must be initialized before calling this method.
     *
     * ```
     * Formbricks.setFragmentManager(supportFragmentMananger)
     * ```
     *
     */
    public fun setFragmentManager(fragmentManager: FragmentManager) {
        this.fragmentManager = fragmentManager
    }

    // SDK Core

    /** One shell for the app's life. A `var` only so tests can run it on a fake SDK Core. */
    internal var shell: SdkCoreShell = makeLiveShell()

    /** [transport] is replaceable for tests only. It also fetches the Loader's files. */
    internal fun makeLiveShell(
        transport: OkHttpSdkCoreTransport = OkHttpSdkCoreTransport()
    ): SdkCoreShell {
        val storage = SharedPreferencesSdkCoreStorage(
            context = { applicationContext },
            logError = { Logger.e(it) }
        )
        // The 2.3 SDK saved its keys in the same file.
        val migration = OldSdkMigration(
            storage = storage,
            oldPreferences = {
                applicationContext.getSharedPreferences(
                    SharedPreferencesSdkCoreStorage.FILE_NAME,
                    Context.MODE_PRIVATE
                )
            },
            log = ::log
        )
        return SdkCoreShell(
            SdkCoreShell.Dependencies(
                loader = SdkCoreLoader(
                    store = SdkCoreCopyStore({ log(SdkCoreLogLevel.WARN, it) }) {
                        SdkCoreCopyStore.defaultRoot(applicationContext)
                    },
                    fetcher = transport,
                    bundled = { BundledSdkCore.load(applicationContext) },
                    log = ::log
                ),
                makeEngine = { SdkCoreEngines.create(applicationContext) },
                storage = storage,
                transport = transport,
                // Read when a survey shows, so a FragmentManager handed over since is the one used.
                presenter = FragmentSurveyPresenter(
                    fragmentManager = { fragmentManager },
                    appUrl = { if (::appUrl.isInitialized) appUrl else null }
                ),
                log = ::log,
                oldSdkData = migration::handOver,
                clearOldSdkUser = migration::clearOldUserKeys
            )
        )
    }

    /** SDK Core's log lines and the shell's own, all gated by `loggingEnabled` in [Logger]. */
    internal fun log(level: SdkCoreLogLevel, message: String) {
        when (level) {
            SdkCoreLogLevel.ERROR -> Logger.e(message)
            SdkCoreLogLevel.WARN -> Logger.w(message)
            SdkCoreLogLevel.INFO -> Logger.i(message)
            SdkCoreLogLevel.DEBUG -> Logger.d(message)
        }
    }

    /** Logs the not-set-up error the way every method did before SDK Core. False when not set up. */
    private fun requireInitialized(): Boolean {
        if (!isInitialized) Logger.e(SDKError.sdkIsNotInitialized)
        return isInitialized
    }

    /** Sends a command and logs a failure as the error it maps to. */
    private fun send(name: String, args: JsonObject = JsonObject(emptyMap())) {
        shell.call(name, args) { result ->
            if (result is SdkCoreCommandResult.Failure) {
                val error = SdkCoreErrorMapping.error(result.code, result.message)
                Logger.e("$name: ${error.message} (${result.message})")
            }
        }
    }

    /** SDK Core's `setAttributes` takes strings and numbers; a number JSON cannot carry is skipped. */
    private fun sendAttributes(attributes: Map<String, AttributeValue>) {
        val bridged = mutableMapOf<String, JsonElement>()
        for ((key, value) in attributes) {
            when (value) {
                is AttributeValue.StringValue -> bridged[key] = JsonPrimitive(value.value)

                is AttributeValue.NumberValue -> if (value.value.isFinite()) {
                    bridged[key] = JsonPrimitive(value.value)
                } else {
                    Logger.w("setAttributes: \"$key\" is not a finite number - the key was skipped")
                }
            }
        }
        send("setAttributes", buildJsonObject { put("attributes", JsonObject(bridged)) })
    }

    /** What [Appearance] holds now; SDK Core passes it on with the next survey it shows. */
    private fun sendAppearance() {
        send("setAppearance", buildJsonObject { put("appearance", Appearance.current.value) })
    }

    /** An Embedded Data value as JSON: null removes the key, dates are ISO 8601. Null for NaN or infinity. */
    private fun embeddedDataJson(value: EmbeddedDataValue?): JsonElement? = when (value) {
        null -> JsonNull

        is EmbeddedDataValue.StringValue -> JsonPrimitive(value.value)

        is EmbeddedDataValue.NumberValue -> value.value.takeIf {
            it.isFinite()
        }?.let(::JsonPrimitive)

        is EmbeddedDataValue.BooleanValue -> JsonPrimitive(value.value)

        is EmbeddedDataValue.DateValue -> JsonPrimitive(value.value.dateString())
    }

    // / Checks if the phone has active network connection
    private fun isInternetAvailable(): Boolean {
        val connectivityManager = applicationContext.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
