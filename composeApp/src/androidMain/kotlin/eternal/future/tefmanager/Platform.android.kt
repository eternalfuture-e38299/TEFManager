package eternal.future.tefmanager

import android.os.Build
import android.content.Context
import android.os.Environment
import android.os.PowerManager
import co.touchlab.kermit.Logger
import okio.Path
import okio.Path.Companion.toPath
import java.io.File
import java.util.Locale

actual object Platform {
    actual val isAndroid: Boolean = true
    @JvmStatic
    actual var isAndroidModuleActive: Boolean = false
    actual val isDesktop: Boolean = false
    actual val isIos: Boolean = false
    actual val isWeb: Boolean = false
    actual val isMobile: Boolean = true

    actual val osName: String = "Android"
    actual val osVersion: String? = Build.VERSION.RELEASE
    actual val deviceModel: String? = Build.MODEL

    val apiLevel: Int = Build.VERSION.SDK_INT
    val manufacturer: String = Build.MANUFACTURER
    val deviceBrand: String = Build.BRAND
    val deviceDisplay: String = Build.DISPLAY

    actual val isMacOS: Boolean = false
    actual val isLinux: Boolean = false
    actual val isWindows: Boolean = false

    actual fun getDirectory(type: String?): Path {
        return try {
            when (type?.lowercase()) {
                "documents" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).path.toPath()
                "data" -> Environment.getDataDirectory().path.toPath()
                "tmp" -> MainActivity.context?.externalCacheDir?.absolutePath?.toPath()?.let { it / "tmp" } ?:
                MainActivity.context?.cacheDir?.let { (it.absolutePath + "/tmp").toPath() } ?:
                (File.createTempFile("temp", "").parent ?: "/tmp").toPath()
                else -> (Environment.getDataDirectory().path + "/" + (type ?: "")).toPath()
            }
        } catch (e: Exception) {
            Logger.e("getDirectory Failed ", e)
            "".toPath()
        }
    }

    actual fun getData(type: String?): Path {
        return MainActivity.context?.getExternalFilesDir(type)?.absolutePath?.toPath() ?:
        MainActivity.context?.dataDir?.let { (it.absolutePath + "/" + (type ?: "")).toPath() } ?: "".toPath()
    }

    actual val dynamicColor: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S


    actual fun getArchitecture(): String =
        if ("arm64-v8a" in Build.SUPPORTED_ABIS) "arm64" else "unknown"

    actual val dynamicLibrarySuffix: String = ".so"
    actual fun getDynamicLibraryName(baseName: String): String = "lib${baseName}.so"

    actual val systemLanguage: String
        get() = Locale.getDefault().language

    actual val systemRegion: String
        get() = Locale.getDefault().country

    actual val systemLocale: String
        get() = "${Locale.getDefault().language}-${Locale.getDefault().country}"

    actual fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val context = MainActivity.context ?: return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    actual fun requestIgnoreBatteryOptimizations() {
        val activity = MainActivity.context as? MainActivity ?: return
        activity.requestBatteryOptimizationExemption {}
    }
}