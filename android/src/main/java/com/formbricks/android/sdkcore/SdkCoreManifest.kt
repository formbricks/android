package com.formbricks.android.sdkcore

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One SDK Core copy the manifest names. [url] is relative to the manifest (`mobile.umd.cjs?v=<sha12>`). */
internal data class SdkCoreManifestCopy(
    val protocol: Int,
    val version: String,
    val sha256: String,
    val url: String
)

/**
 * `/js/sdk/mobile.json`: the SDK Core copies the server offers, newest per protocol (spec section
 * 5). A server from before 6.3 answers 404.
 */
internal object SdkCoreManifest {
    /** `<appUrl>/js/sdk/mobile.json`. A path in the app URL (a server under `BASE_PATH`) is kept. */
    fun url(appUrl: String): String = SdkCoreAppUrl.normalized(appUrl) + "/js/sdk/mobile.json"

    /** The manifest's copies, or null when [json] is not a manifest. Copies it can't read are skipped. */
    fun parse(json: String): List<SdkCoreManifestCopy>? {
        val manifest = try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (ignored: SerializationException) {
            null
        } ?: return null
        val copies = manifest["copies"] as? JsonArray ?: return null
        return copies.mapNotNull { element ->
            val copy = element as? JsonObject ?: return@mapNotNull null
            SdkCoreManifestCopy(
                protocol = (copy["protocol"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                    ?: return@mapNotNull null,
                version = copy.string("version") ?: return@mapNotNull null,
                sha256 = copy.string("sha256") ?: return@mapNotNull null,
                url = copy.string("url") ?: return@mapNotNull null
            )
        }
    }

    /**
     * The copy's file: its `url` resolved against [manifestUrl]. Null unless it is on the app URL's
     * origin, so a manifest can never send the Loader to another server.
     */
    fun fileUrl(copy: SdkCoreManifestCopy, manifestUrl: String, appOrigin: SdkCoreOrigin): String? {
        val resolved = manifestUrl.toHttpUrlOrNull()?.resolve(copy.url)?.toString() ?: return null
        return resolved.takeIf { SdkCoreOrigin.of(it) == appOrigin }
    }
}

internal object SdkCoreAppUrl {
    /** The app URL without trailing slashes, so `https://x.test` and `https://x.test/` share one stored copy. */
    fun normalized(appUrl: String): String = appUrl.trimEnd('/')
}
