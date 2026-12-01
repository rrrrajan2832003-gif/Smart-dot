package com.example

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.database.NoteEntry
import com.example.database.SmartDotDao
import com.example.database.SmartDotDatabase
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Automatic Google Drive (AppData folder) backup & sync manager for Floating Notes.
 * Uses Google Sign-In + Drive REST v3 API so notes automatically sync when created,
 * edited, pinned, or deleted, and restore when signing in on a new device.
 */
object NotesBackupManager {

    private const val TAG = "NotesBackupManager"

    const val BACKUP_FILE_NAME = "smartdot_notes.json"
    private const val DRIVE_APPDATA_SCOPE_URI = "https://www.googleapis.com/auth/drive.appdata"
    private const val OAUTH_SCOPE_STRING = "oauth2:$DRIVE_APPDATA_SCOPE_URI"
    val DRIVE_APPDATA_SCOPE = Scope(DRIVE_APPDATA_SCOPE_URI)

    const val PREF_DRIVE_NAME = "smartdot_notes_drive_prefs"
    const val KEY_DRIVE_EMAIL = "drive_account_email"
    const val KEY_DRIVE_LAST_SYNC = "drive_last_sync_ms"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var autoSyncJob: Job? = null

    @Volatile
    internal var httpClientOverride: OkHttpClient? = null

    @Volatile
    internal var tokenProviderOverride: ((Context) -> String?)? = null

    @Volatile
    internal var signedInEmailOverride: String? = null

    data class ImportResult(
        val importedCount: Int,
        val totalInFile: Int
    )

    data class DriveSyncStatus(
        val signedIn: Boolean,
        val accountEmail: String?,
        val lastSyncTimeMs: Long
    )

    private fun getOkHttpClient(): OkHttpClient {
        return httpClientOverride ?: OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    fun getSignInClient(context: Context): GoogleSignInClient {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(DRIVE_APPDATA_SCOPE)
            .build()
        return GoogleSignIn.getClient(context, gso)
    }

    fun createSignInIntent(context: Context): Intent = getSignInClient(context).signInIntent

    fun getSignedInAccount(context: Context): GoogleSignInAccount? {
        val account = runCatching { GoogleSignIn.getLastSignedInAccount(context) }.getOrNull()
        return if (account != null && runCatching { GoogleSignIn.hasPermissions(account, DRIVE_APPDATA_SCOPE) }.getOrDefault(false)) {
            account
        } else {
            null
        }
    }

    fun isSignedIn(context: Context): Boolean {
        if (!signedInEmailOverride.isNullOrBlank()) return true
        return getSignedInAccount(context) != null
    }

    fun getStatus(context: Context): DriveSyncStatus {
        val prefs = context.getSharedPreferences(PREF_DRIVE_NAME, Context.MODE_PRIVATE)
        val account = getSignedInAccount(context)
        val overrideEmail = signedInEmailOverride
        val isSignedIn = account != null || !overrideEmail.isNullOrBlank()
        val email = when {
            !overrideEmail.isNullOrBlank() -> overrideEmail
            account != null -> (account.email ?: account.displayName ?: prefs.getString(KEY_DRIVE_EMAIL, null)).also { resolved ->
                if (!resolved.isNullOrBlank()) {
                    prefs.edit().putString(KEY_DRIVE_EMAIL, resolved).apply()
                }
            }
            else -> null
        }
        val lastSync = prefs.getLong(KEY_DRIVE_LAST_SYNC, 0L)
        return DriveSyncStatus(signedIn = isSignedIn, accountEmail = email, lastSyncTimeMs = lastSync)
    }

    fun handleSignInResult(context: Context, data: Intent?): Result<String> {
        return runCatching {
            val task = GoogleSignIn.getSignedInAccountFromIntent(data)
            val account = task.getResult(ApiException::class.java)
                ?: throw IllegalStateException("Google Sign-In did not return an account.")
            val email = account.email ?: account.displayName ?: "Google Account"
            context.getSharedPreferences(PREF_DRIVE_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DRIVE_EMAIL, email)
                .apply()
            email
        }
    }

    fun signOut(context: Context, onComplete: (() -> Unit)? = null) {
        autoSyncJob?.cancel()
        signedInEmailOverride = null
        context.getSharedPreferences(PREF_DRIVE_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_DRIVE_EMAIL)
            .remove(KEY_DRIVE_LAST_SYNC)
            .apply()
        val res = runCatching {
            getSignInClient(context).signOut().addOnCompleteListener {
                onComplete?.invoke()
            }
        }
        if (res.isFailure) {
            onComplete?.invoke()
        }
    }

    fun serializeNotesToJson(notes: List<NoteEntry>): String {
        val notesArray = JSONArray()
        notes.forEach { note ->
            notesArray.put(
                JSONObject().apply {
                    put("title", note.title)
                    put("content", note.content)
                    put("timestamp", note.timestamp)
                    put("pinned", note.pinned)
                }
            )
        }
        return JSONObject().apply {
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("notes", notesArray)
        }.toString(2)
    }

    fun parseNotesFromJson(rawJson: String): List<NoteEntry> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()

        val array = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            val root = JSONObject(trimmed)
            root.optJSONArray("notes") ?: JSONArray()
        }

        val now = System.currentTimeMillis()
        val out = ArrayList<NoteEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val content = obj.optString("content", "").trim()
            if (content.isEmpty()) continue
            val title = obj.optString("title", "").trim()
            val timestamp = obj.optLong("timestamp", now).let { if (it > 0L) it else now }
            val pinned = obj.optBoolean("pinned", false)
            out.add(
                NoteEntry(
                    title = title,
                    content = content,
                    timestamp = timestamp,
                    pinned = pinned
                )
            )
        }
        return out
    }

    fun scheduleAutoSync(context: Context, delayMs: Long = 400L) {
        val appContext = context.applicationContext ?: context
        if (!isSignedIn(appContext)) return
        autoSyncJob?.cancel()
        autoSyncJob = syncScope.launch {
            if (delayMs > 0L) delay(delayMs)
            runCatching {
                val dao = SmartDotDatabase.getDatabase(appContext).smartDotDao()
                syncToDrive(appContext, dao)
            }.onFailure { err ->
                Log.w(TAG, "Background Drive auto-sync failed: ${err.localizedMessage}")
            }
        }
    }

    suspend fun syncToDrive(
        context: Context,
        dao: SmartDotDao
    ): Result<Int> {
        return runCatching {
            val appContext = context.applicationContext ?: context
            val token = resolveAccessToken(appContext)
                ?: throw IllegalStateException("Please sign in with Google to sync notes to Google Drive.")
            val notes = dao.getAllNotesSnapshot()
            val json = serializeNotesToJson(notes)
            val client = getOkHttpClient()

            val existingFileId = findAppDataFileId(client, token, BACKUP_FILE_NAME)
            if (existingFileId != null) {
                updateAppDataFile(client, token, existingFileId, json)
            } else {
                uploadNewAppDataFile(client, token, BACKUP_FILE_NAME, json)
            }

            appContext.getSharedPreferences(PREF_DRIVE_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_DRIVE_LAST_SYNC, System.currentTimeMillis())
                .apply()

            notes.size
        }
    }

    suspend fun restoreAndMergeFromDrive(
        context: Context,
        dao: SmartDotDao
    ): Result<ImportResult> {
        return runCatching {
            val appContext = context.applicationContext ?: context
            val token = resolveAccessToken(appContext)
                ?: throw IllegalStateException("Please sign in with Google to restore notes from Google Drive.")
            val client = getOkHttpClient()
            val fileId = findAppDataFileId(client, token, BACKUP_FILE_NAME)
                ?: return@runCatching ImportResult(importedCount = 0, totalInFile = 0)

            val rawJson = downloadAppDataFile(client, token, fileId)
            val parsed = parseNotesFromJson(rawJson)
            val imported = mergeParsedNotesIntoDao(parsed, dao)

            appContext.getSharedPreferences(PREF_DRIVE_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_DRIVE_LAST_SYNC, System.currentTimeMillis())
                .apply()

            ImportResult(importedCount = imported, totalInFile = parsed.size)
        }
    }

    private fun resolveAccessToken(context: Context): String? {
        tokenProviderOverride?.let { override ->
            val t = override.invoke(context)
            if (!t.isNullOrBlank()) return t
        }
        val account = getSignedInAccount(context)?.account ?: return null
        return GoogleAuthUtil.getToken(context, account, OAUTH_SCOPE_STRING)
    }

    private fun findAppDataFileId(client: OkHttpClient, token: String, fileName: String): String? {
        val encodedQuery = URLEncoder.encode("name='$fileName' and trashed=false", "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&q=$encodedQuery&fields=files(id,name,modifiedTime)&pageSize=1"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Drive file lookup failed (${response.code}): $body")
            }
            val files = JSONObject(body).optJSONArray("files") ?: return null
            if (files.length() == 0) return null
            return files.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
        }
    }

    private fun uploadNewAppDataFile(
        client: OkHttpClient,
        token: String,
        fileName: String,
        jsonContent: String
    ): String {
        val boundary = "smartdot_drive_boundary_${System.currentTimeMillis()}"
        val metadata = JSONObject().apply {
            put("name", fileName)
            put("parents", JSONArray().put("appDataFolder"))
        }.toString()

        val multipartPayload = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadata).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(jsonContent).append("\r\n")
            append("--").append(boundary).append("--")
        }

        val mediaType = "multipart/related; boundary=$boundary".toMediaType()
        val request = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
            .addHeader("Authorization", "Bearer $token")
            .post(multipartPayload.toRequestBody(mediaType))
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Drive upload failed (${response.code}): $body")
            }
            return JSONObject(body).optString("id", "")
        }
    }

    private fun updateAppDataFile(
        client: OkHttpClient,
        token: String,
        fileId: String,
        jsonContent: String
    ) {
        val request = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=media")
            .addHeader("Authorization", "Bearer $token")
            .patch(jsonContent.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Drive update failed (${response.code}): $body")
            }
        }
    }

    private fun downloadAppDataFile(
        client: OkHttpClient,
        token: String,
        fileId: String
    ): String {
        val request = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Drive download failed (${response.code}): $body")
            }
            return body
        }
    }

    private suspend fun mergeParsedNotesIntoDao(
        parsed: List<NoteEntry>,
        dao: SmartDotDao
    ): Int {
        if (parsed.isEmpty()) return 0
        val existing = dao.getAllNotesSnapshot()
        val seenKeys = existing.mapTo(HashSet()) { "${it.title.trim()}\u0000${it.content.trim()}" }
        var imported = 0
        for (entry in parsed) {
            val key = "${entry.title.trim()}\u0000${entry.content.trim()}"
            if (seenKeys.add(key)) {
                dao.insertNoteReturningId(entry)
                imported++
            }
        }
        return imported
    }
}
