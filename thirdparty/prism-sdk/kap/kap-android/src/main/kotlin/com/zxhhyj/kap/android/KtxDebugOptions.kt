package com.zxhhyj.kap.android

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import java.io.File
import java.util.Properties

/** 播放默认值与仅调试用的覆盖项；正式版应用从不读取覆盖文件。 / Playback defaults and debug-only overrides. Release apps never read the override file. */
public data class KtxDebugOptions(
    val ringSize: Int? = null,
    val initialFileUpload: Boolean = false,
    val residentFrames: Boolean = false,
    val narrowTeardown: Boolean = false,
    val fastCacheHit: Boolean = false,
    val throttleState: Boolean = true,
    val measure: Boolean = false,
    val earlyCache: Boolean = false,
    val filterTest: Boolean = false,
    val filterAuto: Boolean = false,
    val nativeHue: Boolean = false,
    val filterSource: String = "",
    val holdFrameZero: Boolean = false,
    val heldFrame: Int = 0,
    val surfaceMode: String = "embedded",
    val forcePressed: Boolean = false,
    val filterNormal: Boolean = false,
    val surfaceSource: String = "",
    val legacyFrameUpload: Boolean = false,
) {
    public companion object {
        private data class Loaded(
            val debug: KtxDebugOptions = KtxDebugOptions(),
            val playback: KtxUploadOptions = KtxUploadOptions(),
        )

        @Volatile private var cached: Loaded? = null

        public fun load(context: Context): KtxDebugOptions = loadOptions(context).debug

        internal fun loadUploadOptions(context: Context): KtxUploadOptions = loadOptions(context).playback

        private fun loadOptions(context: Context): Loaded = cached ?: synchronized(this) {
            cached ?: read(context).also { cached = it }
        }

        private fun read(context: Context): Loaded {
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) {
                return Loaded()
            }
            val application = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            if (!ktxExperimentOverridesAllowed(
                    application.flags,
                    application.metaData?.getBoolean("com.zxhhyj.kap.DEBUG_EXPERIMENTS", true) ?: true,
                )) return Loaded()
            val file = File(context.filesDir, "kap-experiments.properties")
            val properties = Properties()
            if (file.isFile) file.inputStream().use { properties.load(it) }
            fun flag(name: String, default: Boolean = false): Boolean =
                properties.getProperty(name, default.toString()).toBooleanStrict()
            val ring = properties.getProperty("ringSize")?.toInt()
            require(ring == null || ring in listOf(4, 8, 16, 32)) { "unsupported experimental ring" }
            val debug = KtxDebugOptions(
                ringSize = ring,
                initialFileUpload = flag("initialFileUpload"),
                residentFrames = flag("residentFrames"),
                narrowTeardown = flag("narrowTeardown"),
                fastCacheHit = flag("fastCacheHit"),
                throttleState = flag("throttleState", default = true),
                measure = flag("measure"),
                earlyCache = flag("earlyCache"),
                filterTest = flag("filterTest"),
                filterAuto = flag("filterAuto"),
                nativeHue = flag("nativeHue"),
                filterSource = properties.getProperty("filterSource", ""),
                holdFrameZero = flag("holdFrameZero"),
                heldFrame = properties.getProperty("heldFrame", "0").toInt().also { require(it >= 0) },
                surfaceMode = properties.getProperty("surfaceMode", "embedded").also {
                    require(it in listOf("embedded", "behind", "top"))
                },
                forcePressed = flag("forcePressed"),
                filterNormal = flag("filterNormal"),
                surfaceSource = properties.getProperty("surfaceSource", ""),
                legacyFrameUpload = flag("legacyFrameUpload"),
            )
            val playback = resolveKtxUploadOptions(properties)
            Log.i("KtxExperiment", "options=$debug upload=$playback")
            return Loaded(debug, playback)
        }
    }
}

internal data class KtxUploadOptions(
    val initialFileUpload: Boolean = true,
    val residentFrames: Boolean = true,
)

internal fun resolveKtxUploadOptions(properties: Properties): KtxUploadOptions = KtxUploadOptions(
    initialFileUpload = properties.getProperty("initialFileUpload", "true").toBooleanStrict(),
    residentFrames = properties.getProperty("residentFrames", "true").toBooleanStrict(),
)

internal fun ktxExperimentOverridesAllowed(applicationFlags: Int, manifestEnabled: Boolean): Boolean =
    applicationFlags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && manifestEnabled
