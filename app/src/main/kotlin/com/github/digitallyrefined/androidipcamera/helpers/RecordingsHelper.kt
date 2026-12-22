package com.github.digitallyrefined.androidipcamera.helpers

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Read/delete access to the recordings folder that [LocalRecorder] writes to.
 *
 * By default this is Movies/AndroidIPCamera on internal storage (MediaStore on API 29+,
 * plain file I/O below). The user can also pick a custom folder via the settings
 * (Storage Access Framework tree URI, e.g. an SD card) — recordings then go there.
 *
 * Recordings are grouped into `YYYY/MM/DD` subfolders. Paths passed in here are relative
 * to the configured root (for example `2026/11/09/clip.mp4`) and are validated before use.
 */
object RecordingsHelper {

    private const val TAG = "RecordingsHelper"

    /** SharedPreferences key storing the tree URI of the user-chosen recording folder. */
    const val PREF_RECORDING_STORAGE_URI = "recording_storage_uri"

    /** SharedPreferences key to include microphone audio in local recordings. */
    const val PREF_RECORD_AUDIO = "record_audio"

    /** Recordings include audio unless the user turns it off. */
    const val DEFAULT_RECORD_AUDIO = true

    /** Top-level public directory used for recordings when no custom folder is configured. */
    const val DEFAULT_PUBLIC_DIR = "Movies"

    /** Default location relative to shared storage. */
    val DEFAULT_RELATIVE_PATH = "$DEFAULT_PUBLIC_DIR/${LocalRecorder.SUBDIR}"

    /** Backwards-compatible alias used by the web UI and other helpers. */
    val relativePath = DEFAULT_RELATIVE_PATH

    data class RecordingEntry(
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val isDirectory: Boolean
    )

    /** Opened recording, ready to be streamed to a client. */
    class OpenRecording(val stream: InputStream, val sizeBytes: Long)

    enum class DeleteResult { DELETED, NOT_FOUND, FAILED }

    /** Space on the drive that holds the recordings folder. */
    data class StorageUsage(val totalBytes: Long, val availableBytes: Long) {
        val usedBytes: Long get() = (totalBytes - availableBytes).coerceAtLeast(0L)
        val usedPercent: Double get() = if (totalBytes > 0) usedBytes * 100.0 / totalBytes else 0.0
    }

    /**
     * Bytes that must be freed before [limitPercent] of the drive is in use. Returns 0 while the
     * drive is below the limit. Pure so the policy is easy to test.
     */
    fun bytesToFree(totalBytes: Long, availableBytes: Long, limitPercent: Int): Long {
        if (totalBytes <= 0) return 0
        val limit = limitPercent.coerceIn(1, 99)
        val keepFree = totalBytes * (100 - limit) / 100
        return (keepFree - availableBytes).coerceAtLeast(0L)
    }

    fun shouldTrim(totalBytes: Long, availableBytes: Long, limitPercent: Int): Boolean =
        bytesToFree(totalBytes, availableBytes, limitPercent) > 0

    /** Total and free space of the drive holding the configured recordings folder, or null. */
    fun storageUsage(context: Context): StorageUsage? {
        val root = storageRoot(context) ?: return null
        return try {
            val stat = StatFs(root.absolutePath)
            val total = stat.blockCountLong * stat.blockSizeLong
            val available = stat.availableBlocksLong * stat.blockSizeLong
            if (total > 0) StorageUsage(total, available) else null
        } catch (e: Exception) {
            Log.w(TAG, "storageUsage failed: ${e.message}")
            null
        }
    }

    /**
     * Deletes the oldest recordings until the drive is below [limitPercent] used, or until no
     * recordings are left. [activePath] supplies the clip currently being written (if any), which
     * is never deleted. Returns the number of files deleted.
     */
    fun trimOldest(context: Context, limitPercent: Int, activePath: () -> String? = { null }): Int {
        val usage = storageUsage(context) ?: return 0
        if (!shouldTrim(usage.totalBytes, usage.availableBytes, limitPercent)) return 0
        var deleted = 0
        for (file in oldestFiles(context)) {
            if (file.path == activePath()) continue
            // Re-read after every delete: the freed space is what decides when to stop, and it
            // avoids relying on file sizes that some storage providers report as 0.
            val now = storageUsage(context) ?: break
            if (!shouldTrim(now.totalBytes, now.availableBytes, limitPercent)) break
            if (delete(context, file.path) == DeleteResult.DELETED) deleted++
        }
        if (deleted > 0) {
            Log.i(TAG, "Deleted $deleted oldest recording(s); drive was ${"%.1f".format(usage.usedPercent)}% full")
        }
        return deleted
    }

    /** True when local recordings should include microphone audio (default on). */
    fun recordAudioEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_RECORD_AUDIO, DEFAULT_RECORD_AUDIO)

    /** Returns the user-chosen folder tree URI, or null when the default location is used. */
    fun customStorageUri(context: Context): Uri? {
        val s = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_RECORDING_STORAGE_URI, null)
        if (s.isNullOrBlank()) return null
        return try { s.toUri() } catch (_: Exception) { null }
    }

    /** Human-readable root folder label for the web UI: the custom folder name or the default path. */
    fun folderLabel(context: Context): String {
        val uri = customStorageUri(context) ?: return DEFAULT_RELATIVE_PATH
        val root = try { DocumentFile.fromTreeUri(context, uri) } catch (_: Exception) { null }
        return root?.name ?: DEFAULT_RELATIVE_PATH
    }

    /** Resolves the user-chosen folder to a DocumentFile, or null when the default is used. */
    internal fun customRoot(context: Context): DocumentFile? {
        val uri = customStorageUri(context) ?: return null
        val root = try { DocumentFile.fromTreeUri(context, uri) } catch (_: Exception) { null }
        return root.takeIf { it?.exists() == true }
    }

    /**
     * Accepts only plain names that resolve inside the recordings folder: no separators,
     * no traversal, no control characters (which would also break response headers).
     */
    fun isValidFileName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }

    /**
     * Normalizes a path relative to the recordings root, returning null when it is unsafe.
     * An empty (or absent) path means the root folder itself.
     */
    fun normalizeRelativePath(raw: String?): String? {
        if (raw.isNullOrEmpty()) return ""
        if (raw.startsWith("/") || raw.startsWith("\\") || raw.contains('\\')) return null
        val parts = raw.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == "." || it == ".." || !isValidFileName(it) }) return null
        return parts.joinToString("/")
    }

    fun list(context: Context, dir: String = ""): List<RecordingEntry> =
        listOrNull(context, dir) ?: emptyList()

    /**
     * Like [list], but null when the folder could not be read. Retention uses this to avoid
     * treating a failed query as an empty folder and deleting something it could not inspect.
     */
    private fun listOrNull(context: Context, dir: String): List<RecordingEntry>? {
        val normalized = normalizeRelativePath(dir) ?: return null
        return when {
            customRoot(context) != null -> listCustom(context, normalized)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> listMediaStore(context, normalized)
            else -> listLegacy(normalized)
        }
    }

    /** Returns null when the file does not exist in the recordings folder. */
    fun open(context: Context, path: String): OpenRecording? {
        val normalized = normalizeRelativePath(path) ?: return null
        if (normalized.isEmpty()) return null
        return when {
            customRoot(context) != null -> openCustom(context, normalized)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> openMediaStore(context, normalized)
            else -> openLegacy(normalized)
        }
    }

    /** Deletes a file, or recursively deletes a folder and everything below it. */
    fun delete(context: Context, path: String): DeleteResult {
        val normalized = normalizeRelativePath(path) ?: return DeleteResult.NOT_FOUND
        if (normalized.isEmpty()) return DeleteResult.NOT_FOUND
        return when {
            customRoot(context) != null -> deleteCustom(context, normalized)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> deleteMediaStore(context, normalized)
            else -> deleteLegacy(normalized)
        }
    }

    // ---------------- Retention (auto-purge) ----------------

    /** SharedPreferences key: delete recordings older than this many days. 0 keeps them forever. */
    const val PREF_RETENTION_DAYS = "recording_retention_days"
    const val DEFAULT_RETENTION_DAYS = 0
    const val MAX_RETENTION_DAYS = 3650

    fun retentionDays(context: Context): Int =
        parseRetentionDays(
            PreferenceManager.getDefaultSharedPreferences(context)
                .getString(PREF_RETENTION_DAYS, null)
        ) ?: DEFAULT_RETENTION_DAYS

    /** Accepts "0".."3650"; null for anything else so callers can ignore bad input. */
    fun parseRetentionDays(raw: String?): Int? =
        raw?.trim()?.toIntOrNull()?.takeIf { it in 0..MAX_RETENTION_DAYS }

    /**
     * `yyyyMMdd` of the oldest day folder that is kept. Day folders sorting before it are
     * purged, so a clip is kept for at least [days] full days and goes within a day after.
     */
    internal fun retentionCutoff(now: Date, days: Int): String {
        val cal = Calendar.getInstance()
        cal.time = now
        cal.add(Calendar.DAY_OF_YEAR, -days)
        return SimpleDateFormat("yyyyMMdd", Locale.US).format(cal.time)
    }

    private fun isDigits(name: String, length: Int) =
        name.length == length && name.all { it in '0'..'9' }

    /** Names produced by [LocalRecorder] in current and earlier releases. */
    private val currentRecordingName = Regex(
        """^\d{4}-\d{2}-\d{2}-\d{6}-(?:manual|motion|continuous|scheduled)(?:-[a-z0-9]+)*(?: \(\d+\))?\.mp4$""",
        RegexOption.IGNORE_CASE,
    )
    private val legacyRecordingName = Regex(
        """^ipcam_\d{8}_\d{6}(?: \(\d+\))?\.mp4$""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * True only for file names the app itself writes. Retention must never delete arbitrary user
     * files that happen to live under a date-shaped folder in the chosen recordings root.
     */
    internal fun isRetentionRecording(name: String): Boolean =
        isValidFileName(name) && (currentRecordingName.matches(name) || legacyRecordingName.matches(name))

    internal data class RetentionSelection(
        val delete: List<String>,
        val kept: List<String>,
    )

    /**
     * Chooses the app recordings in one expired day folder that may be deleted. Directories, other
     * files, the active clip and clips with a pending upload are left untouched.
     */
    internal fun selectRetentionClips(
        entries: List<RecordingEntry>,
        dayPath: String,
        activePath: String?,
        isPendingUpload: (String) -> Boolean,
    ): RetentionSelection {
        val active = activePath?.let { normalizeRelativePath(it) }?.takeIf { it.isNotEmpty() }
        val delete = mutableListOf<String>()
        val kept = mutableListOf<String>()
        for (entry in entries) {
            if (entry.isDirectory || !isRetentionRecording(entry.name)) continue
            val path = "$dayPath/${entry.name}"
            if (active == path || isPendingUpload(path)) kept.add(path) else delete.add(path)
        }
        return RetentionSelection(delete, kept)
    }

    /**
     * True when an expired day folder may be removed after its recordings were deleted: it must
     * still be readable and empty, and the active clip must not live inside it.
     */
    internal fun canRemoveEmptyDayFolder(
        remaining: List<RecordingEntry>?,
        dayPath: String,
        activePath: String?,
    ): Boolean {
        if (remaining == null || remaining.isNotEmpty()) return false
        val active = activePath?.let { normalizeRelativePath(it) }?.takeIf { it.isNotEmpty() }
        return active == null || (active != dayPath && !active.startsWith("$dayPath/"))
    }

    /**
     * Picks the `YYYY/MM/DD` day folders older than [cutoff]. [tree] maps year -> month -> day
     * folder names, as returned by [list]. Only folders named like dates are considered, and
     * [keepPath] (a clip or folder being written right now) is never selected. Pure so the
     * selection logic can be tested with a fixed clock.
     */
    internal fun expiredDayFolders(
        tree: Map<String, Map<String, List<String>>>,
        cutoff: String,
        keepPath: String? = null,
    ): List<String> {
        val keep = keepPath?.let { normalizeRelativePath(it) }?.takeIf { it.isNotEmpty() }
        val out = mutableListOf<String>()
        for ((year, months) in tree) {
            if (!isDigits(year, 4) || year > cutoff.take(4)) continue
            for ((month, days) in months) {
                if (!isDigits(month, 2)) continue
                val monthKey = year + month
                if (monthKey > cutoff.take(6)) continue
                for (day in days) {
                    if (!isDigits(day, 2)) continue
                    val path = "$year/$month/$day"
                    if (monthKey + day >= cutoff) continue
                    if (keep != null && (keep == path || keep.startsWith("$path/"))) continue
                    out.add(path)
                }
            }
        }
        return out.sorted()
    }

    /**
     * Deletes app-created recordings in `YYYY/MM/DD` folders older than the retention setting,
     * then removes expired day folders that became empty and any empty date-named month/year
     * parents. Other files and subdirectories in the recordings root are never touched, even if
     * they live in a date-shaped folder or a custom user-selected folder. A clip being written
     * ([keepPath]) and clips still queued for upload ([isPendingUpload]) are skipped.
     * Returns the number of clips deleted. Blocking: call off the main thread.
     */
    fun purgeExpired(
        context: Context,
        now: Date = Date(),
        keepPath: () -> String? = { null },
        isPendingUpload: (String) -> Boolean = { false },
    ): Int {
        val days = retentionDays(context)
        if (days <= 0) return 0
        val cutoff = retentionCutoff(now, days)
        val expired = expiredDayFolders(folderTree(context), cutoff, keepPath())
        var purged = 0
        var keptClips = 0
        var unreadable = 0
        var failed = 0
        for (dayPath in expired) {
            // Re-check the active clip before every delete: a new segment may have started
            // while the folders above were being listed.
            val active = keepPath()?.let { normalizeRelativePath(it) }?.takeIf { it.isNotEmpty() }
            if (active != null && (active == dayPath || active.startsWith("$dayPath/"))) {
                keptClips++
                continue
            }
            val entries = listOrNull(context, dayPath)
            if (entries == null) {
                // A folder that cannot be read is kept: it may hold a recording or upload.
                unreadable++
                continue
            }
            val selection = selectRetentionClips(entries, dayPath, active, isPendingUpload)
            keptClips += selection.kept.size
            for (filePath in selection.delete) {
                val activeNow = keepPath()?.let { normalizeRelativePath(it) }?.takeIf { it.isNotEmpty() }
                if (activeNow == filePath) {
                    keptClips++
                    continue
                }
                when (deleteRetentionClip(context, filePath)) {
                    DeleteResult.DELETED -> purged++
                    DeleteResult.FAILED -> failed++
                    DeleteResult.NOT_FOUND -> {}
                }
            }
            if (canRemoveEmptyDayFolder(listOrNull(context, dayPath), dayPath, keepPath())) {
                deleteRetentionEmptyFolder(context, dayPath)
            }
        }
        removeEmptyDateParents(context, cutoff, keepPath)
        if (purged > 0 || keptClips > 0) {
            val kept = if (keptClips > 0) ", kept $keptClips clip(s) with an active clip or pending upload" else ""
            Log.i(TAG, "Retention: removed $purged clip(s) older than $days days$kept")
        }
        if (unreadable > 0) {
            Log.w(TAG, "Retention: kept $unreadable day folder(s) that could not be read")
        }
        if (failed > 0) {
            Log.w(TAG, "Retention: $failed clip(s) could not be deleted; they may not belong to this app")
        }
        return purged
    }

    /** Year -> month -> day folder names, keeping only folders shaped like dates. */
    private fun folderTree(context: Context): Map<String, Map<String, List<String>>> {
        val tree = linkedMapOf<String, Map<String, List<String>>>()
        for (year in listOrNull(context, "") ?: return emptyMap()) {
            if (!year.isDirectory || !isDigits(year.name, 4)) continue
            val months = linkedMapOf<String, List<String>>()
            for (month in listOrNull(context, year.name) ?: continue) {
                if (!month.isDirectory || !isDigits(month.name, 2)) continue
                val days = listOrNull(context, "${year.name}/${month.name}")
                    ?.filter { it.isDirectory && isDigits(it.name, 2) }
                    ?.map { it.name }
                    ?: continue
                months[month.name] = days
            }
            tree[year.name] = months
        }
        return tree
    }

    /** Drops date-named month and year folders that are empty and entirely before the cutoff. */
    private fun removeEmptyDateParents(
        context: Context,
        cutoff: String,
        keepPath: () -> String?,
    ) {
        val active = keepPath()?.let { normalizeRelativePath(it) }?.takeIf { it.isNotEmpty() }
        for (year in listOrNull(context, "") ?: return) {
            if (!year.isDirectory || !isDigits(year.name, 4) || year.name > cutoff.take(4)) continue
            for (month in listOrNull(context, year.name) ?: continue) {
                if (!month.isDirectory || !isDigits(month.name, 2)) continue
                val monthKey = year.name + month.name
                if (monthKey >= cutoff.take(6)) continue
                val monthPath = "${year.name}/${month.name}"
                if (active != null && (active == monthPath || active.startsWith("$monthPath/"))) continue
                if (listOrNull(context, monthPath)?.isEmpty() == true) {
                    deleteRetentionEmptyFolder(context, monthPath)
                }
            }
            if (year.name < cutoff.take(4) &&
                (active == null || !active.startsWith("${year.name}/")) &&
                listOrNull(context, year.name)?.isEmpty() == true
            ) {
                deleteRetentionEmptyFolder(context, year.name)
            }
        }
    }

    /**
     * Deletes one recording file for retention. Only a single regular file is removed; folder
     * deletion is never used here, and legacy paths are checked for symlinks and containment.
     */
    private fun deleteRetentionClip(context: Context, path: String): DeleteResult = when {
        customRoot(context) != null -> deleteCustomFile(context, path)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> deleteMediaStoreRecording(context, path)
        isLegacyPathContained(path) -> deleteLegacyFile(path)
        else -> DeleteResult.FAILED
    }

    /** Deletes one date-named folder only after confirming it is still empty. */
    private fun deleteRetentionEmptyFolder(context: Context, path: String): DeleteResult = when {
        customRoot(context) != null -> deleteCustomEmptyFolder(context, path)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> DeleteResult.NOT_FOUND // MediaStore folders are virtual
        isLegacyPathContained(path) -> deleteLegacyEmptyFolder(path)
        else -> DeleteResult.FAILED
    }

    private fun deleteCustomFile(context: Context, path: String): DeleteResult = try {
        val node = findCustomNode(context, path) ?: return DeleteResult.NOT_FOUND
        when {
            !node.isFile -> DeleteResult.FAILED
            node.delete() -> DeleteResult.DELETED
            else -> DeleteResult.FAILED
        }
    } catch (_: Exception) {
        DeleteResult.FAILED
    }

    private fun deleteCustomEmptyFolder(context: Context, path: String): DeleteResult = try {
        val node = findCustomNode(context, path) ?: return DeleteResult.NOT_FOUND
        when {
            !node.isDirectory -> DeleteResult.FAILED
            node.listFiles().isNotEmpty() -> DeleteResult.FAILED
            node.delete() -> DeleteResult.DELETED
            else -> DeleteResult.FAILED
        }
    } catch (_: Exception) {
        DeleteResult.FAILED
    }

    private fun deleteLegacyFile(path: String): DeleteResult = try {
        val node = File(legacyRoot(), path)
        when {
            node.isDirectory -> DeleteResult.FAILED
            !node.isFile -> DeleteResult.NOT_FOUND
            node.delete() -> DeleteResult.DELETED
            else -> DeleteResult.FAILED
        }
    } catch (_: Exception) {
        DeleteResult.FAILED
    }

    private fun deleteLegacyEmptyFolder(path: String): DeleteResult = try {
        val node = File(legacyRoot(), path)
        when {
            !node.isDirectory -> DeleteResult.FAILED
            node.delete() -> DeleteResult.DELETED // File.delete only removes an empty directory
            else -> DeleteResult.FAILED
        }
    } catch (_: Exception) {
        DeleteResult.FAILED
    }

    /** True when [relative] resolves to the same place without following a symlink below the root. */
    private fun isLegacyPathContained(relative: String): Boolean = try {
        val root = legacyRoot().canonicalFile
        val expected = File(root, relative).absolutePath
        File(legacyRoot(), relative).canonicalPath == expected
    } catch (_: Exception) {
        false
    }

    /**
     * Returns (creating when needed) a nested directory below the custom SAF root.
     * Used by [LocalRecorder] for its YYYY/MM/DD output folders.
     */
    fun ensureCustomDirectory(context: Context, relativeDir: String): DocumentFile? {
        val normalized = normalizeRelativePath(relativeDir) ?: return null
        var current = customRoot(context) ?: return null
        if (normalized.isEmpty()) return current
        for (segment in normalized.split('/')) {
            val existing = try { current.findFile(segment) } catch (_: Exception) { null }
            current = existing?.takeIf { it.isDirectory }
                ?: (try { current.createDirectory(segment) } catch (_: Exception) { null })
                ?: return null
        }
        return current
    }

    // ---- Storage housekeeping ----

    private data class StoredFile(val path: String, val sizeBytes: Long, val modifiedMs: Long)

    /** Root path of the volume that holds the recordings (default storage or the SAF volume). */
    private fun storageRoot(context: Context): File? {
        val uri = customStorageUri(context) ?: return Environment.getExternalStorageDirectory()
        val docId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot resolve custom folder document id: ${e.message}")
            return null
        }
        val volumeId = docId.substringBefore(':')
        val manager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return null
        val volume = try {
            manager.storageVolumes.firstOrNull { (it.uuid ?: "primary").equals(volumeId, ignoreCase = true) }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot enumerate storage volumes: ${e.message}")
            null
        }
        return volumeRoot(volume)
    }

    @Suppress("DEPRECATION")
    private fun volumeRoot(volume: StorageVolume?): File? {
        if (volume == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return volume.directory
        // StorageVolume.getDirectory() only exists on API 30+; older releases expose getPathFile().
        return try {
            val method = StorageVolume::class.java.getMethod("getPathFile")
            method.invoke(volume) as? File
        } catch (e: Exception) {
            Log.w(TAG, "Cannot resolve storage volume path: ${e.message}")
            null
        }
    }

    private fun oldestFiles(context: Context): List<StoredFile> = when {
        customRoot(context) != null -> customFiles(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> mediaStoreFiles(context)
        else -> legacyFiles()
    }.sortedBy { it.modifiedMs }

    private fun customFiles(context: Context): List<StoredFile> {
        val root = customRoot(context) ?: return emptyList()
        val out = mutableListOf<StoredFile>()

        fun walk(folder: DocumentFile, prefix: String) {
            val children = try {
                folder.listFiles()
            } catch (_: Exception) {
                return
            }
            for (child in children) {
                val name = child.name?.takeIf { isValidFileName(it) } ?: continue
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    walk(child, path)
                } else if (child.isFile && name.endsWith(".mp4", ignoreCase = true)) {
                    out.add(StoredFile(path, safeSize(child), safeLastModified(child)))
                }
            }
        }

        walk(root, "")
        return out
    }

    private fun mediaStoreFiles(context: Context): List<StoredFile> {
        val root = relativePath.trimEnd('/')
        val out = mutableListOf<StoredFile>()
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING}=0"
        try {
            context.contentResolver.query(
                mediaStoreCollection(),
                arrayOf(
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media.RELATIVE_PATH
                ),
                selection,
                arrayOf("$root%"),
                null
            )?.use { c ->
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val modifiedCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                val pathCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val rowPath = c.getString(pathCol)?.trimEnd('/') ?: continue
                    if (rowPath != root && !rowPath.startsWith("$root/")) continue
                    val name = c.getString(nameCol) ?: continue
                    if (!isValidFileName(name) || !name.endsWith(".mp4", ignoreCase = true)) continue
                    val relDir = rowPath.removePrefix(root).trim('/')
                    val path = if (relDir.isEmpty()) name else "$relDir/$name"
                    out.add(StoredFile(path, c.getLong(sizeCol), c.getLong(modifiedCol) * 1000L))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "oldestFiles failed: ${e.message}")
        }
        return out
    }

    private fun legacyFiles(): List<StoredFile> {
        val out = mutableListOf<StoredFile>()

        fun walk(dir: File, prefix: String) {
            val children = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: return
            for (child in children) {
                if (!isValidFileName(child.name)) continue
                val path = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) walk(child, path)
                else if (child.isFile && child.name.endsWith(".mp4", ignoreCase = true)) {
                    out.add(StoredFile(path, child.length(), child.lastModified()))
                }
            }
        }

        walk(legacyRoot(), "")
        return out
    }

    // ---- Custom folder (Storage Access Framework / SD card) ----

    private fun listCustom(context: Context, dir: String): List<RecordingEntry>? {
        val folder = findCustomDir(context, dir) ?: return null
        return try {
            val children = folder.listFiles()
            val directories = children
                .filter { it.isDirectory }
                .mapNotNull { file ->
                    file.name?.takeIf { it.isNotBlank() }?.let {
                        RecordingEntry(it, 0L, safeLastModified(file), true)
                    }
                }
                .sortedByDescending { it.name }
            val files = children
                .filter { it.isFile }
                .mapNotNull { file ->
                    file.name?.takeIf { it.isNotBlank() }?.let {
                        RecordingEntry(it, safeSize(file), safeLastModified(file), false)
                    }
                }
                .sortedByDescending { it.lastModifiedMs }
            directories + files
        } catch (_: Exception) {
            null
        }
    }

    private fun findCustomDir(context: Context, dir: String): DocumentFile? {
        val root = customRoot(context) ?: return null
        if (dir.isEmpty()) return root
        var current = root
        for (segment in dir.split('/')) {
            current = try {
                current.listFiles().firstOrNull { it.isDirectory && it.name == segment }
            } catch (_: Exception) {
                null
            } ?: return null
        }
        return current
    }

    /** Resolves a file or folder below the custom root. */
    private fun findCustomNode(context: Context, path: String): DocumentFile? {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val folder = findCustomDir(context, dir) ?: return null
        return try {
            folder.listFiles().firstOrNull { it.name == name }
        } catch (_: Exception) {
            null
        }
    }

    private fun findCustomFile(context: Context, path: String): DocumentFile? =
        findCustomNode(context, path)?.takeIf { it.isFile }

    /** Deletes a SAF file or recursively deletes a folder and everything below it. */
    private fun deleteCustomNode(node: DocumentFile): Boolean {
        if (node.isDirectory) {
            val children = try {
                node.listFiles()
            } catch (_: Exception) {
                return false
            }
            for (child in children) {
                if (!deleteCustomNode(child)) return false
            }
        }
        return try {
            node.delete()
        } catch (_: Exception) {
            false
        }
    }

    private fun openCustom(context: Context, path: String): OpenRecording? = try {
        val file = findCustomFile(context, path) ?: return null
        val stream = context.contentResolver.openInputStream(file.uri) ?: return null
        OpenRecording(stream, if (safeSize(file) > 0) safeSize(file) else stream.available().toLong())
    } catch (_: Exception) {
        null
    }

    private fun deleteCustom(context: Context, path: String): DeleteResult = try {
        val node = findCustomNode(context, path) ?: return DeleteResult.NOT_FOUND
        if (deleteCustomNode(node)) DeleteResult.DELETED else DeleteResult.FAILED
    } catch (_: Exception) {
        DeleteResult.FAILED
    }

    private fun safeSize(file: DocumentFile): Long = try {
        file.length()
    } catch (_: Exception) {
        0L
    }

    private fun safeLastModified(file: DocumentFile): Long = try {
        file.lastModified()
    } catch (_: Exception) {
        0L
    }

    // ---- API 29+ (MediaStore / scoped storage) ----

    private fun mediaStoreCollection(): Uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    private fun listMediaStore(context: Context, dir: String): List<RecordingEntry>? {
        val root = relativePath.trimEnd('/')
        val target = if (dir.isEmpty()) root else "$root/$dir"
        val directories = LinkedHashMap<String, Long>()
        val files = mutableListOf<RecordingEntry>()
        // LIKE + exact filter afterwards: RELATIVE_PATH trailing-slash handling has varied
        // across Android releases, and this also lets us derive the immediate subfolders.
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING}=0"
        try {
            val cursor = context.contentResolver.query(
                mediaStoreCollection(),
                arrayOf(
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media.RELATIVE_PATH
                ),
                selection,
                arrayOf("$root%"),
                null
            ) ?: return null
            cursor.use { c ->
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val modifiedCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                val pathCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val rowPath = c.getString(pathCol)?.trimEnd('/') ?: continue
                    if (rowPath != target && !rowPath.startsWith("$target/")) continue
                    val name = c.getString(nameCol) ?: continue
                    val modifiedMs = c.getLong(modifiedCol) * 1000L
                    if (rowPath == target) {
                        files.add(RecordingEntry(name, c.getLong(sizeCol), modifiedMs, false))
                    } else {
                        val childDir = rowPath.removePrefix("$target/").substringBefore('/')
                        if (childDir.isNotEmpty()) {
                            directories[childDir] = maxOf(directories[childDir] ?: 0L, modifiedMs)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "list($dir) failed: ${e.message}")
            return null
        }
        val directoryEntries = directories.map { (name, modified) ->
            RecordingEntry(name, 0L, modified, true)
        }.sortedByDescending { it.name }
        return directoryEntries + files.sortedByDescending { it.lastModifiedMs }
    }

    private data class MediaRecording(val id: Long, val sizeBytes: Long)

    /**
     * Resolves a recording to its MediaStore row. Uses the same tolerant lookup as
     * [listMediaStore] instead of an exact `RELATIVE_PATH = ?` selection: some builds
     * store the path with a trailing slash, which silently turns equality matches empty.
     */
    private fun findMediaRecording(context: Context, path: String): MediaRecording? {
        val root = relativePath.trimEnd('/')
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val target = if (dir.isEmpty()) root else "$root/$dir"
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING}=0"
        return try {
            context.contentResolver.query(
                mediaStoreCollection(),
                arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.RELATIVE_PATH
                ),
                selection,
                arrayOf("$target%"),
                null
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val pathCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)
                while (c.moveToNext()) {
                    if (c.getString(pathCol)?.trimEnd('/') != target) continue
                    if (c.getString(nameCol) == name) {
                        return MediaRecording(c.getLong(idCol), c.getLong(sizeCol))
                    }
                }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "find($path) failed: ${e.message}")
            null
        }
    }

    private fun openMediaStore(context: Context, path: String): OpenRecording? {
        val recording = findMediaRecording(context, path) ?: return null
        val uri = ContentUris.withAppendedId(mediaStoreCollection(), recording.id)
        return try {
            val stream = context.contentResolver.openInputStream(uri) ?: return null
            OpenRecording(stream, if (recording.sizeBytes > 0) recording.sizeBytes else stream.available().toLong())
        } catch (e: Exception) {
            Log.w(TAG, "open($path) failed: ${e.message}")
            null
        }
    }

    private fun deleteMediaStore(context: Context, path: String): DeleteResult {
        val fileResult = deleteMediaStoreRecording(context, path)
        if (fileResult != DeleteResult.NOT_FOUND) return fileResult
        return deleteMediaStoreFolder(context, path)
    }

    /** Deletes exactly one MediaStore row; never falls back to deleting a whole folder. */
    private fun deleteMediaStoreRecording(context: Context, path: String): DeleteResult {
        val recording = findMediaRecording(context, path) ?: return DeleteResult.NOT_FOUND
        val uri = ContentUris.withAppendedId(mediaStoreCollection(), recording.id)
        return try {
            if (context.contentResolver.delete(uri, null, null) > 0) DeleteResult.DELETED
            else DeleteResult.FAILED
        } catch (e: Exception) {
            // Scoped storage refuses deletes of items this app does not own
            Log.w(TAG, "delete($path) failed: ${e.message}")
            DeleteResult.FAILED
        }
    }

    /**
     * MediaStore folders are virtual: a folder exists only as the common prefix of its
     * files' `RELATIVE_PATH`. Deleting one means deleting every row at or below it.
     */
    private fun deleteMediaStoreFolder(context: Context, path: String): DeleteResult {
        val target = "${relativePath.trimEnd('/')}/$path"
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING}=0"
        val ids = mutableListOf<Long>()
        try {
            context.contentResolver.query(
                mediaStoreCollection(),
                arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.RELATIVE_PATH),
                selection,
                arrayOf("$target%"),
                null
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val pathCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val rowPath = c.getString(pathCol)?.trimEnd('/') ?: continue
                    if (rowPath == target || rowPath.startsWith("$target/")) {
                        ids.add(c.getLong(idCol))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "delete folder($path) query failed: ${e.message}")
            return DeleteResult.FAILED
        }
        if (ids.isEmpty()) return DeleteResult.NOT_FOUND

        var failed = false
        for (id in ids) {
            val uri = ContentUris.withAppendedId(mediaStoreCollection(), id)
            try {
                if (context.contentResolver.delete(uri, null, null) <= 0) failed = true
            } catch (e: Exception) {
                Log.w(TAG, "delete folder($path) item $id failed: ${e.message}")
                failed = true
            }
        }
        return if (failed) DeleteResult.FAILED else DeleteResult.DELETED
    }

    // ---- API 24-28 (legacy file I/O) ----

    @Suppress("DEPRECATION")
    private fun legacyRoot(): File =
        File(Environment.getExternalStoragePublicDirectory(DEFAULT_PUBLIC_DIR), LocalRecorder.SUBDIR)

    private fun legacyDir(dir: String): File =
        if (dir.isEmpty()) legacyRoot() else File(legacyRoot(), dir)

    private fun legacyFile(path: String): File? = File(legacyRoot(), path).takeIf { it.isFile }

    private fun listLegacy(dir: String): List<RecordingEntry>? {
        val children = try {
            legacyDir(dir).listFiles()
        } catch (_: Exception) {
            null
        } ?: return null
        val directories = children
            .filter { it.isDirectory }
            .map { RecordingEntry(it.name, 0L, it.lastModified(), true) }
            .sortedByDescending { it.name }
        val files = children
            .filter { it.isFile }
            .map { RecordingEntry(it.name, it.length(), it.lastModified(), false) }
            .sortedByDescending { it.lastModifiedMs }
        return directories + files
    }

    private fun openLegacy(path: String): OpenRecording? = try {
        val file = legacyFile(path) ?: return null
        OpenRecording(file.inputStream(), file.length())
    } catch (_: Exception) {
        null
    }

    private fun deleteLegacy(path: String): DeleteResult = try {
        val node = File(legacyRoot(), path)
        when {
            node.isFile -> if (node.delete()) DeleteResult.DELETED else DeleteResult.FAILED
            node.isDirectory -> if (node.deleteRecursively()) DeleteResult.DELETED else DeleteResult.FAILED
            else -> DeleteResult.NOT_FOUND
        }
    } catch (_: Exception) {
        DeleteResult.FAILED
    }
}
