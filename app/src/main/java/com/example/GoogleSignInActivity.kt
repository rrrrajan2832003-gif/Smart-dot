package com.example

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.firebase.auth.FirebaseUser

/**
 * Transparent helper Activity to invoke Jetpack Credential Manager Google Sign-In
 * from non-Activity contexts (such as FloatingService / Floating Notes overlay).
 */
class GoogleSignInActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NotesCloudRepository.onGoogleSignInClicked(
            activity = this,
            scope = lifecycleScope,
            onAuthSuccess = { user ->
                val cb = pendingCallback
                pendingCallback = null
                cb?.invoke(user, null)
                finish()
            },
            onAuthError = { errorMsg ->
                val cb = pendingCallback
                pendingCallback = null
                cb?.invoke(null, errorMsg)
                finish()
            },
            onAuthCancelled = {
                val cb = pendingCallback
                pendingCallback = null
                cb?.invoke(null, null)
                finish()
            }
        )
    }

    override fun onDestroy() {
        if (isFinishing) {
            pendingCallback = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        internal var pendingCallback: ((FirebaseUser?, String?) -> Unit)? = null

        fun launch(
            context: Context,
            onResult: (user: FirebaseUser?, errorMessage: String?) -> Unit
        ) {
            pendingCallback = onResult
            val intent = Intent(context, GoogleSignInActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                context.startActivity(intent)
            }.onFailure { err ->
                pendingCallback = null
                onResult(null, err.localizedMessage ?: "Unable to launch Google Sign-In")
            }
        }
    }
}
