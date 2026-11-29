package com.example

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.example.database.NoteEntry
import com.example.database.SmartDotDao
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class OperationType(val value: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write"),
}

@Keep
@IgnoreExtraProperties
data class CloudNote(
    @DocumentId val id: String = "",
    val userId: String = "",
    val localId: Long = 0L,
    val title: String = "",
    val content: String = "",
    val pinned: Boolean = false,
    val localUpdatedAt: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

object NotesCloudRepository {

    private const val TAG_AUTH = "Auth"
    private const val TAG_FIRESTORE_ERROR = "FirestoreError"
    private const val MAX_TITLE_LEN = 200
    private const val MAX_CONTENT_LEN = 20000

    fun ensureFirebaseInitialized(context: Context): Boolean {
        return runCatching {
            val appContext = context.applicationContext
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext) != null
            } else {
                true
            }
        }.getOrDefault(false)
    }

    fun getCurrentUser(context: Context): FirebaseUser? {
        if (!ensureFirebaseInitialized(context)) return null
        return runCatching { Firebase.auth.currentUser }.getOrNull()
    }

    fun isSignedIn(context: Context): Boolean = getCurrentUser(context)?.uid?.isNotBlank() == true

    fun getSignedInEmail(context: Context): String? = getCurrentUser(context)?.email

    fun getFirestore(context: Context): FirebaseFirestore {
        ensureFirebaseInitialized(context)
        val dbId = context.applicationContext.getString(R.string.firestore_database_id)
        return FirebaseFirestore.getInstance(dbId)
    }

    fun handleFirestoreError(exception: Throwable, operationType: OperationType, path: String?): String {
        val causes = generateSequence(exception) { it.cause }
        val rootError = causes.firstOrNull { it is FirebaseFirestoreException }
            ?: causes.firstOrNull { it !is CancellationException }
            ?: exception

        val currentUser = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
        val providerInfoList = currentUser?.providerData?.map { provider ->
            JSONObject().apply {
                put("providerId", provider.providerId)
                put("email", provider.email)
            }
        } ?: emptyList()

        val authInfoJson = JSONObject().apply {
            put("userId", currentUser?.uid)
            put("email", currentUser?.email)
            put("emailVerified", currentUser?.isEmailVerified)
            put("tenantId", currentUser?.tenantId)
            put("providerInfo", JSONArray(providerInfoList))
        }

        val errorInfoJson = JSONObject().apply {
            put("error", rootError.message ?: rootError.toString())
            put("operationType", operationType.value)
            put("path", path)
            put("authInfo", authInfoJson)
        }

        val jsonString = errorInfoJson.toString()
        Log.e(TAG_FIRESTORE_ERROR, "Firestore Error: $jsonString")
        return jsonString
    }

    fun attemptAutoSignIn(
        context: Context,
        scope: CoroutineScope,
        onAuthSuccess: () -> Unit,
        onUnauthenticated: () -> Unit
    ) {
        if (!ensureFirebaseInitialized(context)) {
            onUnauthenticated()
            return
        }
        if (Firebase.auth.currentUser != null) {
            onAuthSuccess()
            return
        }
        val clientId = try {
            context.getString(R.string.default_web_client_id)
        } catch (_: Exception) {
            onUnauthenticated()
            return
        }
        if (clientId.isBlank()) {
            onUnauthenticated()
            return
        }
        val credentialManager = CredentialManager.create(context)
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(true)
            .setServerClientId(clientId)
            .setAutoSelectEnabled(true)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()
        scope.launch {
            try {
                val cred = credentialManager.getCredential(context, request).credential
                if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                    Firebase.auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                    onAuthSuccess()
                } else {
                    onUnauthenticated()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onUnauthenticated()
            }
        }
    }

    fun onGoogleSignInClicked(
        activity: Activity,
        scope: CoroutineScope,
        onAuthSuccess: (FirebaseUser?) -> Unit,
        onAuthError: (String) -> Unit,
        onAuthCancelled: () -> Unit = {}
    ) {
        if (!ensureFirebaseInitialized(activity)) {
            onAuthError("Firebase is not initialized.")
            return
        }
        val clientId = try {
            activity.getString(R.string.default_web_client_id)
        } catch (_: Exception) {
            onAuthError("Google Sign-In configuration missing: default_web_client_id not found")
            return
        }
        if (clientId.isBlank()) {
            onAuthError("Google Sign-In Web Client ID is empty")
            return
        }
        val credentialManager = CredentialManager.create(activity)
        val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(signInOption)
            .build()
        scope.launch {
            try {
                val cred = credentialManager.getCredential(activity, request).credential
                if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                    Firebase.auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                    onAuthSuccess(Firebase.auth.currentUser)
                } else {
                    onAuthError("Unexpected credential type")
                }
            } catch (e: GetCredentialCancellationException) {
                Log.w(TAG_AUTH, "Google Sign-In flow cancelled or dismissed: ${e.message}", e)
                onAuthCancelled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG_AUTH, "Google Sign-In failed", e)
                onAuthError(e.localizedMessage ?: "Sign in failed")
            }
        }
    }

    fun signOut(
        context: Context,
        scope: CoroutineScope,
        onSignOutComplete: () -> Unit = {}
    ) {
        val credentialManager = CredentialManager.create(context)
        scope.launch {
            withContext(NonCancellable) {
                try {
                    credentialManager.clearCredentialState(ClearCredentialStateRequest())
                } catch (e: Exception) {
                    Log.w(TAG_AUTH, "Failed to clear credential state: ${e.message}")
                } finally {
                    if (ensureFirebaseInitialized(context)) {
                        runCatching { Firebase.auth.signOut() }
                    }
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        onSignOutComplete()
                    }
                }
            }
        }
    }

    private fun requireUserId(context: Context): String {
        val uid = getCurrentUser(context)?.uid
        if (uid.isNullOrBlank()) {
            throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
        }
        return uid
    }

    fun sanitizeCloudId(rawId: String): String {
        val cleaned = rawId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        return cleaned.take(128).ifBlank { "note_${System.currentTimeMillis()}" }
    }

    suspend fun upsertNoteToCloud(
        context: Context,
        dao: SmartDotDao,
        note: NoteEntry
    ): Result<String> {
        var docPath = "users/${getCurrentUser(context)?.uid ?: "unauthenticated"}/notes"
        return try {
            val uid = requireUserId(context)
            val db = getFirestore(context)
            val safeTitle = note.title.trim().take(MAX_TITLE_LEN)
            val safeContent = note.content.take(MAX_CONTENT_LEN)
            val safeLocalId = note.id.coerceAtLeast(0L)
            val safeUpdatedAt = note.timestamp.coerceAtLeast(0L)
            val collection = db.collection("users").document(uid).collection("notes")

            val existingCloudId = note.cloudId.trim()
            if (existingCloudId.isNotEmpty() && existingCloudId.matches(Regex("^[a-zA-Z0-9_\\-]{1,128}$"))) {
                val docRef = collection.document(existingCloudId)
                docPath = docRef.path
                val snap = docRef.get().await()
                if (snap.exists()) {
                    docRef.update(
                        mapOf(
                            "localId" to safeLocalId,
                            "title" to safeTitle,
                            "content" to safeContent,
                            "pinned" to note.pinned,
                            "localUpdatedAt" to safeUpdatedAt,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                    return Result.success(existingCloudId)
                }
            }

            val docRef = if (existingCloudId.isNotEmpty()) {
                collection.document(sanitizeCloudId(existingCloudId))
            } else {
                collection.document()
            }
            docPath = docRef.path
            val payload = mapOf(
                "userId" to uid,
                "localId" to safeLocalId,
                "title" to safeTitle,
                "content" to safeContent,
                "pinned" to note.pinned,
                "localUpdatedAt" to safeUpdatedAt,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            if (note.id > 0L && note.cloudId != docRef.id) {
                dao.updateNoteCloudId(note.id, docRef.id)
            }
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteNoteFromCloud(
        context: Context,
        cloudId: String
    ): Result<Unit> {
        if (cloudId.isBlank() || !isSignedIn(context)) return Result.success(Unit)
        var docPath = "users/${getCurrentUser(context)?.uid ?: "unauthenticated"}/notes/$cloudId"
        return try {
            val uid = requireUserId(context)
            val safeId = sanitizeCloudId(cloudId)
            val db = getFirestore(context)
            val docRef = db.collection("users").document(uid).collection("notes").document(safeId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun syncNotesWithDao(
        context: Context,
        dao: SmartDotDao
    ): Result<Int> {
        var listPath = "users/${getCurrentUser(context)?.uid ?: "unauthenticated"}/notes"
        return try {
            val uid = requireUserId(context)
            val db = getFirestore(context)
            val collection = db.collection("users").document(uid).collection("notes")
            listPath = collection.path

            val snapshot = collection.get().await()
            val cloudNotes = snapshot.documents.mapNotNull { doc ->
                runCatching {
                    doc.toObject(CloudNote::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }.getOrNull()
            }

            val localNotes = dao.getAllNotesSnapshot()
            val cloudById = cloudNotes.associateBy { it.id }
            val matchedCloudIds = mutableSetOf<String>()
            var syncedCount = 0

            // Push or reconcile all local notes
            for (local in localNotes) {
                val matchedCloud = when {
                    local.cloudId.isNotBlank() -> cloudById[local.cloudId]
                    else -> cloudNotes.firstOrNull {
                        it.localId == local.id &&
                            it.title == local.title &&
                            it.content == local.content
                    }
                }
                if (matchedCloud == null) {
                    upsertNoteToCloud(context, dao, local).onSuccess { syncedCount++ }
                } else {
                    matchedCloudIds.add(matchedCloud.id)
                    if (local.cloudId != matchedCloud.id && local.id > 0L) {
                        dao.updateNoteCloudId(local.id, matchedCloud.id)
                    }
                    val cloudTs = matchedCloud.localUpdatedAt
                    val localTs = local.timestamp
                    if (cloudTs > localTs) {
                        dao.updateNote(
                            local.copy(
                                title = matchedCloud.title,
                                content = matchedCloud.content,
                                pinned = matchedCloud.pinned,
                                timestamp = cloudTs.coerceAtLeast(1L),
                                cloudId = matchedCloud.id
                            )
                        )
                        syncedCount++
                    } else if (localTs > cloudTs || local.pinned != matchedCloud.pinned ||
                        local.title != matchedCloud.title || local.content != matchedCloud.content
                    ) {
                        upsertNoteToCloud(context, dao, local.copy(cloudId = matchedCloud.id))
                            .onSuccess { syncedCount++ }
                    }
                }
            }

            // Pull cloud-only notes down to Room
            for (cloud in cloudNotes) {
                if (cloud.id in matchedCloudIds || cloud.id.isBlank()) continue
                val existingLocal = dao.getNoteByCloudId(cloud.id)
                if (existingLocal == null) {
                    dao.insertNote(
                        NoteEntry(
                            title = cloud.title,
                            content = cloud.content,
                            timestamp = cloud.localUpdatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            pinned = cloud.pinned,
                            cloudId = cloud.id
                        )
                    )
                    syncedCount++
                }
            }

            Result.success(syncedCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, listPath)
            Result.failure(e)
        }
    }
}
