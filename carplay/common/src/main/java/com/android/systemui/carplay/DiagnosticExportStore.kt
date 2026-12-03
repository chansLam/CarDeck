package com.android.systemui.carplay

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import com.android.systemui.carplay.util.AppLog
import java.io.File
import java.io.IOException

class DiagnosticExportCleanupException(message: String, cause: Throwable) : IOException(message, cause)

/** Saves a diagnostic report without depending on an OEM's document-picker activity (ported from CarDeck). */
object DiagnosticExportStore {
    data class SavedReport(
        val uri: Uri,
        val savedInApp: Boolean = false,
        val savedPath: String? = null,
        val storedFile: File? = null,
    ) {
        /** Absolute path of the underlying file when available (even for app-private fallback). */
        val filePath: String?
            get() = savedPath ?: storedFile?.absolutePath

        fun delete(context: Context): Boolean = if (storedFile != null) {
            !storedFile.exists() || storedFile.delete()
        } else {
            runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        }
    }

    /** Android 4.4 / 9 / 11+ head units without working Downloads storage can still export privately. */
    @JvmStatic
    @JvmOverloads
    fun saveWithoutPicker(
        context: Context,
        fileName: String,
        report: String,
        preferredRoot: File? = null,
        defaultDownloadsRoot: File? = null,
    ): SavedReport {
        if (preferredRoot != null) {
            return saveSelectedDirectory(preferredRoot, fileName, report)
        }

        val publicDownload = runCatching {
            SavedReport(
                uri = Api29DiagnosticDownloads.save(context.contentResolver, fileName, report),
                savedPath = "Download/CarDeck/$fileName",
            )
        }
        publicDownload.getOrNull()?.let { return it }
        val publicDownloadFailure = publicDownload.exceptionOrNull()
        if (publicDownloadFailure is DiagnosticExportCleanupException) throw publicDownloadFailure
        publicDownloadFailure?.takeUnless {
            it is ClassNotFoundException || it is NoSuchFieldException
        }?.let {
            AppLog.w("DiagnosticExportStore", "save to MediaStore Downloads failed; trying legacy Downloads", it)
        }

        val legacyDownload = runCatching { saveLegacyDownloads(fileName, report, defaultDownloadsRoot) }
        legacyDownload.getOrNull()?.let { return it }
        val legacyDownloadFailure = legacyDownload.exceptionOrNull()
        if (legacyDownloadFailure is DiagnosticExportCleanupException) throw legacyDownloadFailure
        legacyDownloadFailure?.let {
            AppLog.w("DiagnosticExportStore", "save to Downloads failed; falling back privately", it)
        }
        return try {
            val externalFiles = context.getExternalFilesDir(null)
            if (externalFiles != null) {
                saveInDirectory(context, File(externalFiles, "diagnostic-reports"), fileName, report)
            } else {
                saveInDirectory(context, File(context.filesDir, "diagnostic-reports"), fileName, report, savedInApp = true)
            }
        } catch (error: Exception) {
            if (error is DiagnosticExportCleanupException) throw error
            saveInDirectory(context, File(context.filesDir, "diagnostic-reports"), fileName, report, savedInApp = true)
        }
    }

    /** Exposes writable USB-like volumes to the in-app destination picker. */
    @JvmStatic
    fun availableUsbVolumes(context: Context): List<File> {
        val candidates = linkedSetOf<File>()
        runCatching {
            context.getExternalFilesDirs(null)?.drop(1)?.filterNotNull()?.forEach { candidates.add(it) }
        }
        val usbName = Regex("(?i).*(usb|udisk|usbotg|otg|removable|external_usb).*")
        for (base in listOf("/storage", "/mnt", "/mnt/media_rw")) {
            for (child in File(base).listFiles().orEmpty()) {
                if (!child.isDirectory) continue
                if (usbName.matches(child.name)) candidates.add(child)
                for (sub in child.listFiles().orEmpty()) {
                    if (sub.isDirectory && (usbName.matches(child.name) || usbName.matches(sub.name))) {
                        candidates.add(sub)
                    }
                }
            }
        }
        return dedupeExportRoots(candidates.filter { it.isDirectory && it.canWrite() })
    }

    /**
     * Head units often expose a single USB volume through several mount points at once.
     * Dedupe by canonical path so each physical volume appears once.
     */
    @JvmStatic
    fun dedupeExportRoots(candidates: List<File>): List<File> {
        val seen = linkedSetOf<String>()
        val roots = mutableListOf<File>()
        for (candidate in candidates) {
            val key = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
            if (seen.add(key)) roots.add(File(key))
        }
        return roots
    }

    private fun saveLegacyDownloads(fileName: String, report: String, rootOverride: File?): SavedReport {
        val downloads = rootOverride
            ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.isDirectory && !downloads.mkdirs()) {
            throw IOException("Downloads directory is unavailable")
        }
        return saveSelectedDirectory(downloads, fileName, report)
    }

    private fun saveSelectedDirectory(directory: File, fileName: String, report: String): SavedReport {
        val root = directory.canonicalFile
        if (!root.isDirectory || !root.canWrite()) throw IOException("Report destination is unavailable")
        val file = File(root, fileName).canonicalFile
        if (file.parentFile != root || file.exists()) throw IOException("Report destination is unavailable")
        try {
            file.writeText(report, Charsets.UTF_8)
            return SavedReport(Uri.fromFile(file), savedPath = file.absolutePath, storedFile = file)
        } catch (error: Exception) {
            if (file.exists() && !file.delete()) {
                throw DiagnosticExportCleanupException("Could not clean up the incomplete report", error)
            }
            throw error
        }
    }

    private fun saveInDirectory(
        context: Context,
        directory: File,
        fileName: String,
        report: String,
        savedInApp: Boolean = false,
    ): SavedReport {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Report storage is unavailable")
        val file = File.createTempFile(fileName.removeSuffix(".txt") + "-", ".txt", directory)
        try {
            file.writeText(report, Charsets.UTF_8)
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.diagnostic-reports", file)
            }.getOrElse { Uri.fromFile(file) }
            // Retain only the newest eight reports; never prune the export being returned.
            directory.listFiles()?.filter { it != file && it.isFile }
                ?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
            return SavedReport(
                uri = uri,
                savedInApp = savedInApp,
                savedPath = if (savedInApp) null else file.absolutePath,
                storedFile = file,
            )
        } catch (error: Exception) {
            if (file.exists() && !file.delete()) {
                throw DiagnosticExportCleanupException("Could not clean up the incomplete report", error)
            }
            throw error
        }
    }

    @JvmStatic
    fun write(resolver: ContentResolver, uri: Uri, report: String) {
        val stream = resolver.openOutputStream(uri)
            ?: throw IOException("Report destination is unavailable")
        stream.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
    }
}
