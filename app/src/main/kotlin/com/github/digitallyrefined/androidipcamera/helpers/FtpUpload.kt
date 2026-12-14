package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPSClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Persisted FTP upload settings. The password lives in SecureStorage. */
object FtpSettings {
    const val PREF_ENABLED = "ftp_enabled"
    const val PREF_HOST = "ftp_host"
    const val PREF_PORT = "ftp_port"
    const val PREF_USER = "ftp_user"
    const val PREF_REMOTE_PATH = "ftp_remote_path"
    const val PREF_PASSIVE = "ftp_passive"
    const val PREF_TLS = "ftp_tls"
    const val PREF_DELETE_AFTER = "ftp_delete_after_upload"
    const val PREF_STATUS = "ftp_last_status"
    const val PREF_ERROR = "ftp_last_error"
    const val PREF_UPLOADED = "ftp_last_uploaded_path"

    const val DEFAULT_PORT = 21
    const val DEFAULT_REMOTE_PATH = "/AndroidIPCamera"

    data class Config(
        val enabled: Boolean,
        val host: String,
        val port: Int,
        val user: String,
        val remotePath: String,
        val passive: Boolean,
        val tls: Boolean,
        val deleteAfterUpload: Boolean,
    )

    fun read(context: Context): Config = read(PreferenceManager.getDefaultSharedPreferences(context))

    fun read(prefs: SharedPreferences): Config = Config(
        enabled = prefs.getBoolean(PREF_ENABLED, false),
        host = prefs.getString(PREF_HOST, "")?.trim().orEmpty(),
        port = (prefs.getString(PREF_PORT, DEFAULT_PORT.toString())?.toIntOrNull() ?: DEFAULT_PORT)
            .coerceIn(1, 65535),
        user = prefs.getString(PREF_USER, "")?.trim().orEmpty(),
        remotePath = prefs.getString(PREF_REMOTE_PATH, DEFAULT_REMOTE_PATH)?.trim().orEmpty()
            .ifBlank { DEFAULT_REMOTE_PATH },
        passive = prefs.getBoolean(PREF_PASSIVE, true),
        tls = prefs.getBoolean(PREF_TLS, false),
        deleteAfterUpload = prefs.getBoolean(PREF_DELETE_AFTER, false),
    )

    fun password(context: Context): String =
        SecureStorage(context).getSecureString(SecureStorage.KEY_FTP_PASSWORD, "") ?: ""

    fun setStatus(context: Context, status: String, error: String? = null, uploaded: String? = null) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putString(PREF_STATUS, status)
            putString(PREF_ERROR, error)
            if (uploaded != null) putString(PREF_UPLOADED, uploaded)
        }
    }

    fun status(prefs: SharedPreferences): String = prefs.getString(PREF_STATUS, "idle") ?: "idle"
    fun lastError(prefs: SharedPreferences): String? = prefs.getString(PREF_ERROR, null)
    fun lastUploaded(prefs: SharedPreferences): String? = prefs.getString(PREF_UPLOADED, null)
}

/** Pure path helpers shared by the worker and tests. */
object FtpUploadPolicy {
    /** The remote file path preserving the recording's `YYYY/MM/DD/name.mp4` structure. */
    fun remoteFile(base: String, relativePath: String): String {
        val cleanBase = base.trim().ifBlank { FtpSettings.DEFAULT_REMOTE_PATH }.trimEnd('/')
        val cleanRelative = relativePath.trim().trimStart('/').replace('\\', '/')
        return "$cleanBase/$cleanRelative"
    }

    /** Parent directories from the base down to the file's folder, in creation order. */
    fun remoteDirectories(base: String, relativePath: String): List<String> {
        val file = remoteFile(base, relativePath)
        val parts = file.trimStart('/').split('/').filter { it.isNotBlank() }
        if (parts.size <= 1) return emptyList()
        val out = ArrayList<String>(parts.size)
        var current = if (file.startsWith('/')) "/" else ""
        for (i in 0 until parts.size - 1) {
            current = if (current.isEmpty() || current == "/") {
                (if (current == "/") "/" else "") + parts[i]
            } else {
                "$current/${parts[i]}"
            }
            out.add(current)
        }
        return out
    }

    fun workName(relativePath: String): String = "ftp-" + relativePath.hashCode().toUInt().toString(16)
}

/** Enqueues one durable WorkManager upload per finished recording. */
object FtpUploadScheduler {
    private const val TAG = "FtpUpload"

    fun enqueue(context: Context, relativePath: String) {
        val config = FtpSettings.read(context)
        if (!config.enabled || config.host.isBlank()) return
        val data = Data.Builder().putString(FtpUploadWorker.KEY_PATH, relativePath).build()
        val request = OneTimeWorkRequestBuilder<FtpUploadWorker>()
            .setInputData(data)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            FtpUploadPolicy.workName(relativePath),
            ExistingWorkPolicy.KEEP,
            request,
        )
        FtpSettings.setStatus(context, "queued")
    }

    /**
     * True while an upload for [relativePath] is still queued or running, so retention never
     * deletes a clip the user asked to upload. WorkManager knows the unique work name even for
     * jobs queued by an older app version. On a query failure the clip is treated as pending;
     * keeping a file is safer than deleting one that was not uploaded yet.
     */
    fun hasPendingUpload(context: Context, relativePath: String): Boolean {
        val config = FtpSettings.read(context)
        if (!config.enabled || config.host.isBlank()) return false
        return try {
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(FtpUploadPolicy.workName(relativePath))
                .get()
                .any { !it.state.isFinished }
        } catch (e: Exception) {
            Log.w(TAG, "Could not check the upload queue for retention: ${e.message}")
            true
        }
    }
}

/** Uploads one finished recording to the configured FTP/FTPS server. */
class FtpUploadWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {
    override fun doWork(): Result {
        val path = inputData.getString(KEY_PATH) ?: return Result.failure()
        val config = FtpSettings.read(applicationContext)
        if (!config.enabled || config.host.isBlank()) return Result.success()
        val opened = RecordingsHelper.open(applicationContext, path)
        if (opened == null) {
            // The clip may have been deleted by retention before the upload; nothing to send.
            FtpSettings.setStatus(applicationContext, "idle")
            return Result.success()
        }
        FtpSettings.setStatus(applicationContext, "uploading")
        var client: FTPClient? = null
        try {
            client = if (config.tls) {
                FTPSClient("TLS", false).apply {
                    execPBSZ(0)
                    execPROT("P")
                }
            } else {
                FTPClient()
            }
            client.connectTimeout = 15_000
            client.defaultTimeout = 30_000
            client.connect(config.host, config.port)
            val login = if (config.user.isBlank()) {
                client.login("anonymous", "anonymous@")
            } else {
                client.login(config.user, FtpSettings.password(applicationContext))
            }
            if (!login) {
                FtpSettings.setStatus(applicationContext, "error", "login failed")
                try { client.disconnect() } catch (_: Exception) {}
                return Result.failure()
            }
            client.setFileType(FTP.BINARY_FILE_TYPE)
            if (config.passive) client.enterLocalPassiveMode() else client.enterLocalActiveMode()
            for (dir in FtpUploadPolicy.remoteDirectories(config.remotePath, path)) {
                client.makeDirectory(dir)
            }
            val remote = FtpUploadPolicy.remoteFile(config.remotePath, path)
            // Ensure the final folder exists (makeDirectory is idempotent).
            client.makeDirectory(remote.substringBeforeLast('/', ""))
            val ok = opened.stream.use { input -> client.storeFile(remote, input) }
            if (!ok) {
                FtpSettings.setStatus(applicationContext, "error", "upload rejected (${client.replyString?.trim()})")
                return Result.retry()
            }
            FtpSettings.setStatus(applicationContext, "done", uploaded = path)
            if (config.deleteAfterUpload) {
                try { RecordingsHelper.delete(applicationContext, path) } catch (_: Exception) {}
            }
            return Result.success()
        } catch (e: Exception) {
            FtpSettings.setStatus(applicationContext, "error", e.message ?: e.javaClass.simpleName)
            return if (e is IOException || e is javax.net.ssl.SSLException) Result.retry() else Result.failure()
        } finally {
            opened.stream.close()
            try { client?.logout() } catch (_: Exception) {}
            try { client?.disconnect() } catch (_: Exception) {}
        }
    }

    companion object {
        const val KEY_PATH = "recording_path"
    }
}

/** One-shot connection test used by the web UI's Test button. */
object FtpConnectionTester {
    fun test(context: Context, onResult: (Boolean, String) -> Unit) {
        Thread({
            val config = FtpSettings.read(context)
            if (config.host.isBlank()) {
                onResult(false, "host is empty")
                return@Thread
            }
            var client: FTPClient? = null
            try {
                client = if (config.tls) FTPSClient("TLS", false) else FTPClient()
                client.connectTimeout = 10_000
                client.defaultTimeout = 10_000
                client.connect(config.host, config.port)
                val ok = if (config.user.isBlank()) {
                    client.login("anonymous", "anonymous@")
                } else {
                    client.login(config.user, FtpSettings.password(context))
                }
                if (!ok) {
                    onResult(false, "login failed")
                } else {
                    onResult(true, "connected")
                }
            } catch (e: Exception) {
                onResult(false, e.message ?: e.javaClass.simpleName)
            } finally {
                try { client?.logout() } catch (_: Exception) {}
                try { client?.disconnect() } catch (_: Exception) {}
            }
        }, "FtpConnectionTest").apply { isDaemon = true }.start()
    }
}
