package com.nuvio.tv.core.branding

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

object AppBrandingStorage {
    private const val PREFS_NAME = "nuvio_app_branding"
    private const val KEY_CUSTOM_NAME = "custom_app_name"
    private const val KEY_CUSTOM_LOGO_PATH = "custom_logo_path"
    private const val KEY_LOGO_MODE = "logo_mode"
    private const val KEY_LOGO_VERSION = "logo_version"
    internal const val MAX_LOGO_DIMENSION_PX = 512
    internal const val MAX_LOGO_FILE_BYTES = 10 * 1024 * 1024

    private sealed interface PickerOutcome {
        data class Picked(val uri: Uri) : PickerOutcome
        data object Cancelled : PickerOutcome
        data object LaunchFailed : PickerOutcome
    }

    private val lock = Any()
    private var appContext: Context? = null
    private var activityRef: WeakReference<ComponentActivity>? = null
    private var openImageLauncher: ActivityResultLauncher<Intent>? = null
    private var pendingContinuation: CancellableContinuation<PickerOutcome>? = null

    fun initialize(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
        }
    }

    fun bindActivity(activity: ComponentActivity) {
        synchronized(lock) {
            appContext = activity.applicationContext
            activityRef = WeakReference(activity)
        }
        openImageLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            val outcome = if (uri != null) PickerOutcome.Picked(uri) else PickerOutcome.Cancelled
            val cont = synchronized(lock) {
                pendingContinuation.also { pendingContinuation = null }
            }
            if (cont != null && cont.isActive) cont.resume(outcome)
        }
    }

    fun unbindActivity(activity: ComponentActivity) {
        synchronized(lock) {
            if (activityRef?.get() === activity) {
                activityRef = null
                openImageLauncher = null
            }
        }
    }

    val supportsSystemImagePicker: Boolean
        get() {
            val ctx = appContext ?: return false
            val probe = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            return runCatching { probe.resolveActivity(ctx.packageManager) != null }.getOrDefault(false)
        }

    fun load(): AppBrandingState {
        val ctx = synchronized(lock) { appContext } ?: return AppBrandingState()
        return runCatching {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val name = prefs.getString(KEY_CUSTOM_NAME, null)?.takeIf { it.isNotBlank() }
            val logoPath = prefs.getString(KEY_CUSTOM_LOGO_PATH, null)?.takeIf { it.isNotBlank() }
            val modeName = prefs.getString(KEY_LOGO_MODE, AppBrandingLogoMode.AUTO.name)
            val mode = runCatching { AppBrandingLogoMode.valueOf(modeName.orEmpty()) }
                .getOrDefault(AppBrandingLogoMode.AUTO)
            val version = prefs.getLong(KEY_LOGO_VERSION, 0L)
            AppBrandingState(
                customAppName = name,
                customLogoPath = logoPath,
                logoMode = mode,
                logoVersion = version
            )
        }.getOrDefault(AppBrandingState())
    }

    fun save(state: AppBrandingState) {
        val ctx = synchronized(lock) { appContext } ?: return
        runCatching {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().apply {
                if (state.customAppName.isNullOrBlank()) remove(KEY_CUSTOM_NAME)
                else putString(KEY_CUSTOM_NAME, state.customAppName)
                if (state.customLogoPath.isNullOrBlank()) remove(KEY_CUSTOM_LOGO_PATH)
                else putString(KEY_CUSTOM_LOGO_PATH, state.customLogoPath)
                putString(KEY_LOGO_MODE, state.logoMode.name)
                putLong(KEY_LOGO_VERSION, state.logoVersion)
            }.commit()
        }
    }

    fun customLogoExists(path: String): Boolean =
        path.isNotBlank() && runCatching { File(path).isFile }.getOrDefault(false)

    fun readCustomLogoBytes(path: String): ByteArray? =
        runCatching {
            val file = File(path)
            if (file.isFile) file.readBytes() else null
        }.getOrNull()

    fun deleteCustomLogo(path: String?) {
        runCatching {
            if (!path.isNullOrBlank()) File(path).delete()
            synchronized(lock) { appContext }?.let { ctx ->
                File(File(ctx.filesDir, "branding"), "custom_logo.png").delete()
            }
        }
    }

    fun loadCustomLogoBitmap(path: String?): Bitmap? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val file = File(path)
            if (file.isFile) BitmapFactory.decodeFile(file.absolutePath) else null
        }.getOrNull()
    }

    suspend fun saveCustomLogoBytes(rawBytes: ByteArray): AppBrandingLogoImportResult =
        withContext(Dispatchers.IO) {
            val ctx = synchronized(lock) { appContext }
                ?: return@withContext AppBrandingLogoImportResult.Error("Storage unavailable")
            if (rawBytes.isEmpty()) {
                return@withContext AppBrandingLogoImportResult.Error("Image file was empty.")
            }
            if (rawBytes.size > MAX_LOGO_FILE_BYTES) {
                return@withContext AppBrandingLogoImportResult.Error("Image file is too large (maximum 10 MB).")
            }
            runCatching {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                    return@withContext AppBrandingLogoImportResult.Error("Selected file is not a valid image.")
                }
                var sampleSize = 1
                while (boundsOpts.outWidth / sampleSize > MAX_LOGO_DIMENSION_PX * 2 ||
                    boundsOpts.outHeight / sampleSize > MAX_LOGO_DIMENSION_PX * 2
                ) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                    ?: return@withContext AppBrandingLogoImportResult.Error("Could not decode image.")
                val scaled = try {
                    val maxDim = max(decoded.width, decoded.height)
                    if (maxDim > MAX_LOGO_DIMENSION_PX) {
                        val ratio = MAX_LOGO_DIMENSION_PX.toFloat() / maxDim.toFloat()
                        val targetW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                        val targetH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                            if (it !== decoded) decoded.recycle()
                        }
                    } else {
                        decoded
                    }
                } catch (err: Throwable) {
                    decoded.recycle()
                    throw err
                }
                val dir = File(ctx.filesDir, "branding").apply { if (!exists()) mkdirs() }
                val target = File(dir, "custom_logo.png")
                val temp = File(dir, "custom_logo.png.tmp")
                try {
                    FileOutputStream(temp).use { out ->
                        check(scaled.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Failed to encode PNG" }
                        out.flush()
                    }
                } finally {
                    scaled.recycle()
                }
                if (!temp.renameTo(target)) {
                    if (target.exists()) target.delete()
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                }
                AppBrandingLogoImportResult.Success(target.absolutePath)
            }.getOrElse { err ->
                AppBrandingLogoImportResult.Error(err.message ?: "Failed to save custom logo.")
            }
        }

    suspend fun pickAndSaveCustomLogo(): AppBrandingLogoImportResult {
        val ctx = synchronized(lock) { appContext }
            ?: return AppBrandingLogoImportResult.Error("Storage unavailable")
        val launcher = synchronized(lock) { openImageLauncher }
            ?: return AppBrandingLogoImportResult.Error("System file picker is unavailable on this TV. Use QR upload or URL.")
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        val hasHandler = runCatching { intent.resolveActivity(ctx.packageManager) != null }.getOrDefault(false)
        if (!hasHandler) {
            return AppBrandingLogoImportResult.Error("System file picker is unavailable on this TV. Use QR upload or URL.")
        }
        val outcome = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<PickerOutcome> { cont ->
                synchronized(lock) {
                    pendingContinuation?.cancel()
                    pendingContinuation = cont
                }
                cont.invokeOnCancellation {
                    synchronized(lock) {
                        if (pendingContinuation === cont) pendingContinuation = null
                    }
                }
                try {
                    launcher.launch(intent)
                } catch (_: Throwable) {
                    synchronized(lock) {
                        if (pendingContinuation === cont) pendingContinuation = null
                    }
                    if (cont.isActive) cont.resume(PickerOutcome.LaunchFailed)
                }
            }
        }
        val uri = when (outcome) {
            is PickerOutcome.Picked -> outcome.uri
            PickerOutcome.Cancelled -> return AppBrandingLogoImportResult.Cancelled
            PickerOutcome.LaunchFailed -> return AppBrandingLogoImportResult.Error(
                "System file picker is unavailable on this TV. Use QR upload or URL."
            )
        }
        var tooLarge = false
        val rawBytes = withContext(Dispatchers.IO) {
            runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_LOGO_FILE_BYTES) {
                            tooLarge = true
                            return@use null
                        }
                        out.write(buf, 0, read)
                    }
                    out.toByteArray()
                }
            }.getOrNull()
        }
        if (tooLarge) {
            return AppBrandingLogoImportResult.Error("Selected image is too large (maximum 10 MB).")
        }
        if (rawBytes == null) {
            return AppBrandingLogoImportResult.Error("Unable to read selected image file.")
        }
        return saveCustomLogoBytes(rawBytes)
    }
}
