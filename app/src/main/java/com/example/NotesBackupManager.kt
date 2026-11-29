package com.example

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.database.NoteEntry
import com.example.database.SmartDotDao
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Self-contained local JSON Export/Import & Android Share/Drive Backup manager
 * for Floating Notes (no Firebase or external backend configuration required).
 */
object NotesBackupManager {

    const val BACKUP_FILE_NAME = "SmartDot_Notes_Backup.json"

    data class ExportResult(
        val count: Int,
        val locationLabel: String,
        val shareUri: Uri?
    )

    data class ImportResult(
        val importedCount: Int,
        val totalInFile: Int
    )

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

    suspend fun exportNotesToDocuments(
        context: Context,
        dao: SmartDotDao
    ): Result<ExportResult> {
        return runCatching {
            val notes = dao.getAllNotesSnapshot()
            val json = serializeNotesToJson(notes)

            val cacheFile = File(context.cacheDir, BACKUP_FILE_NAME)
            cacheFile.writeText(json, Charsets.UTF_8)
            val shareUri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", cacheFile)
            }.getOrNull()

            var locationLabel: String? = null

            // 1. Write to shared Documents/SmartDot_Notes_Backup.json via MediaStore (Android 10+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                locationLabel = writeToMediaStoreDocuments(context, json)
            }

            // 2. Fallback / pre-Q public Documents folder
            if (locationLabel == null) {
                val publicDocs = runCatching {
                    @Suppress("DEPRECATION")
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                }.getOrNull()
                if (publicDocs != null) {
                    val savedPublic = runCatching {
                        if (!publicDocs.exists()) publicDocs.mkdirs()
                        val target = File(publicDocs, BACKUP_FILE_NAME)
                        target.writeText(json, Charsets.UTF_8)
                        "Documents/$BACKUP_FILE_NAME"
                    }.getOrNull()
                    if (savedPublic != null) {
                        locationLabel = savedPublic
                    }
                }
            }

            // 3. App-scoped Documents fallback (never requires runtime storage permission)
            if (locationLabel == null) {
                val appDocsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
                if (!appDocsDir.exists()) appDocsDir.mkdirs()
                val appFile = File(appDocsDir, BACKUP_FILE_NAME)
                appFile.writeText(json, Charsets.UTF_8)
                locationLabel = "Documents/$BACKUP_FILE_NAME"
            }

            ExportResult(
                count = notes.size,
                locationLabel = locationLabel,
                shareUri = shareUri
            )
        }
    }

    suspend fun importNotesFromDocuments(
        context: Context,
        dao: SmartDotDao
    ): Result<ImportResult> {
        return runCatching {
            val rawJson = readBackupFromDocuments(context)
                ?: throw IllegalStateException("No $BACKUP_FILE_NAME found in Documents. Export or pick a JSON file first.")
            val parsed = parseNotesFromJson(rawJson)
            val imported = mergeParsedNotesIntoDao(parsed, dao)
            ImportResult(importedCount = imported, totalInFile = parsed.size)
        }
    }

    suspend fun importNotesFromUri(
        context: Context,
        uri: Uri,
        dao: SmartDotDao
    ): Result<ImportResult> {
        return runCatching {
            val rawJson = context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.bufferedReader(Charsets.UTF_8).readText()
            } ?: throw IllegalStateException("Unable to open selected backup file.")
            val parsed = parseNotesFromJson(rawJson)
            val imported = mergeParsedNotesIntoDao(parsed, dao)
            ImportResult(importedCount = imported, totalInFile = parsed.size)
        }
    }

    suspend fun createShareBackupIntent(
        context: Context,
        dao: SmartDotDao
    ): Result<Intent> {
        return exportNotesToDocuments(context, dao).map { export ->
            val shareUri = export.shareUri
                ?: throw IllegalStateException("Unable to prepare backup file for sharing.")
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, shareUri)
                putExtra(Intent.EXTRA_SUBJECT, "SmartDot Notes Backup (${export.count} notes)")
                putExtra(
                    Intent.EXTRA_TEXT,
                    "SmartDot_Notes_Backup.json (${export.count} notes)"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Intent.createChooser(sendIntent, "Save or Share Notes Backup (Drive / Gmail)").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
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

    private fun writeToMediaStoreDocuments(context: Context, json: String): String? {
        return runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Files.getContentUri("external")

            // Remove any prior SmartDot_Notes_Backup.json created by our app so there is a single clean file
            runCatching {
                resolver.delete(
                    collection,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                    arrayOf(BACKUP_FILE_NAME)
                )
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_FILE_NAME)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val itemUri = resolver.insert(collection, values) ?: return@runCatching null
            resolver.openOutputStream(itemUri, "w")?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return@runCatching null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(itemUri, doneValues, null, null)
            }
            "Documents/$BACKUP_FILE_NAME"
        }.getOrNull()
    }

    private fun readBackupFromDocuments(context: Context): String? {
        // 1. Check MediaStore Documents
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fromMediaStore = runCatching {
                val resolver = context.contentResolver
                val collection = MediaStore.Files.getContentUri("external")
                val projection = arrayOf(MediaStore.MediaColumns._ID)
                resolver.query(
                    collection,
                    projection,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                    arrayOf(BACKUP_FILE_NAME),
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                        val uri = android.content.ContentUris.withAppendedId(collection, id)
                        resolver.openInputStream(uri)?.use { it.bufferedReader(Charsets.UTF_8).readText() }
                    } else null
                }
            }.getOrNull()
            if (!fromMediaStore.isNullOrBlank()) return fromMediaStore
        }

        // 2. Check public Documents folder
        val publicFile = runCatching {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), BACKUP_FILE_NAME)
        }.getOrNull()
        if (publicFile != null && publicFile.exists() && publicFile.canRead()) {
            val content = runCatching { publicFile.readText(Charsets.UTF_8) }.getOrNull()
            if (!content.isNullOrBlank()) return content
        }

        // 3. Check app-scoped Documents folder
        val appDocsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val appFile = File(appDocsDir, BACKUP_FILE_NAME)
        if (appFile.exists() && appFile.canRead()) {
            val content = runCatching { appFile.readText(Charsets.UTF_8) }.getOrNull()
            if (!content.isNullOrBlank()) return content
        }
        return null
    }
}
