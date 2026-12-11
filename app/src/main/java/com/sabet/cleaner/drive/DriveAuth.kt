package com.sabet.cleaner.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/** Thrown when the user has to (re)approve Google Drive access in the UI. */
class NeedsSignInException(val pendingIntent: PendingIntent?) :
    Exception("Google Drive access needs to be approved again. Open the app and sign in.")

/**
 * Gets OAuth access tokens for Google Drive using the Google Identity
 * AuthorizationClient. Only the `drive.file` scope is requested, so the app
 * can see only the files it created itself.
 */
object DriveAuth {
    const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"

    @Volatile private var cachedToken: String? = null

    private fun request(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE_DRIVE_FILE)))
            .build()

    /** Starts authorization. If the result has a resolution, the UI must launch it. */
    suspend fun authorize(context: Context): AuthorizationResult =
        Identity.getAuthorizationClient(context).authorize(request()).await()

    fun resultFromIntent(context: Context, data: Intent?): AuthorizationResult =
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)

    fun remember(token: String?) {
        cachedToken = token
    }

    /** Returns a valid token without UI, or throws [NeedsSignInException]. */
    suspend fun token(context: Context, forceRefresh: Boolean = false): String {
        if (!forceRefresh) cachedToken?.let { return it }
        if (forceRefresh) {
            cachedToken?.let { old ->
                withContext(Dispatchers.IO) {
                    runCatching { GoogleAuthUtil.clearToken(context, old) }
                }
            }
            cachedToken = null
        }
        val result = authorize(context)
        if (result.hasResolution()) throw NeedsSignInException(result.pendingIntent)
        val token = result.accessToken ?: throw NeedsSignInException(null)
        cachedToken = token
        return token
    }

    suspend fun signOut(context: Context) {
        cachedToken?.let { old ->
            withContext(Dispatchers.IO) { runCatching { GoogleAuthUtil.clearToken(context, old) } }
        }
        cachedToken = null
    }
}
