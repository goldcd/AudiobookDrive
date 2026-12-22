package com.goldcd.audiobookdrive.drive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.tasks.await
import java.security.MessageDigest

sealed class DriveAuthOutcome {
    data class Authorized(val accessToken: String, val email: String?) : DriveAuthOutcome()
    data class NeedsResolution(val pendingIntent: PendingIntent) : DriveAuthOutcome()
    data class Failed(val message: String) : DriveAuthOutcome()
}

/**
 * Manages Google OAuth 2.0 authorization for Google Drive using Play Services Identity AuthorizationClient.
 *
 * Scopes requested (minimal read-only + hidden app-data footprint):
 * - drive.readonly: Strictly read-only access to scan and download .m4b audiobooks from My Drive
 *   and folders shared with the user. Zero permission to modify or delete user Drive files.
 * - drive.appdata: Read/write private app configuration, library mounts, catalog caches, and listening
 *   positions inside Google Drive's hidden `appDataFolder` (invisible in My Drive).
 */
class GoogleAuthManager(private val context: Context) {

    companion object {
        const val SCOPE_DRIVE_READONLY = "https://www.googleapis.com/auth/drive.readonly"
        const val SCOPE_DRIVE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"
        const val SCOPE_EMAIL = "email"
    }

    private val authClient get() = Identity.getAuthorizationClient(context)

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var tokenExpiryEpochMs: Long = 0L

    private fun buildRequest(): AuthorizationRequest {
        return AuthorizationRequest.builder()
            .setRequestedScopes(
                listOf(
                    Scope(SCOPE_DRIVE_READONLY),
                    Scope(SCOPE_DRIVE_APPDATA),
                    Scope(SCOPE_EMAIL)
                )
            )
            .build()
    }

    suspend fun authorizeInteractiveOrSilent(): DriveAuthOutcome {
        return try {
            val result = authClient.authorize(buildRequest()).await()
            handleAuthResult(result)
        } catch (e: Exception) {
            val raw = e.localizedMessage ?: "Google Drive authorization failed (${e.javaClass.simpleName})."
            val friendly = if (raw.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) || raw.contains("28477")) {
                "OAuth Client ID not registered in Google Cloud Console yet for ${context.packageName}. Expand 'Need Google Cloud OAuth Client ID?' below to copy your Package & SHA-1."
            } else {
                raw
            }
            DriveAuthOutcome.Failed(friendly)
        }
    }

    fun handleResolutionIntent(data: Intent?): DriveAuthOutcome {
        if (data == null) return DriveAuthOutcome.Failed("Sign-in canceled.")
        return try {
            val result = authClient.getAuthorizationResultFromIntent(data)
            handleAuthResult(result)
        } catch (e: Exception) {
            DriveAuthOutcome.Failed(e.localizedMessage ?: "Could not complete Google authorization.")
        }
    }

    private fun handleAuthResult(result: AuthorizationResult): DriveAuthOutcome {
        if (result.hasResolution()) {
            val pi = result.pendingIntent
            if (pi != null) {
                return DriveAuthOutcome.NeedsResolution(pi)
            }
        }
        val token = result.accessToken
        return if (!token.isNullOrBlank()) {
            cachedToken = token
            tokenExpiryEpochMs = System.currentTimeMillis() + 45 * 60 * 1000L
            val email = result.toGoogleSignInAccount()?.email
            DriveAuthOutcome.Authorized(token, email)
        } else {
            DriveAuthOutcome.Failed("Google authorization did not return an access token.")
        }
    }

    /**
     * Obtains a valid access token for background sync / downloads, refreshing silently when needed.
     */
    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh && !cachedToken.isNullOrBlank() && now < tokenExpiryEpochMs) {
            return cachedToken
        }
        return try {
            val result = authClient.authorize(buildRequest()).await()
            if (!result.hasResolution() && !result.accessToken.isNullOrBlank()) {
                cachedToken = result.accessToken
                tokenExpiryEpochMs = now + 45 * 60 * 1000L
                cachedToken
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun clearCachedToken() {
        cachedToken = null
        tokenExpiryEpochMs = 0L
    }

    /**
     * Computes this APK's runtime signing SHA-1 fingerprint so the user can copy-paste it directly
     * into Google Cloud Console -> Credentials -> Create OAuth Client ID (Android).
     */
    @Suppress("DEPRECATION")
    fun getSigningSha1Fingerprint(): String {
        return try {
            val pkgBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                val signingInfo = info.signingInfo
                if (signingInfo?.hasMultipleSigners() == true) {
                    signingInfo.apkContentsSigners.firstOrNull()?.toByteArray()
                } else {
                    signingInfo?.signingCertificateHistory?.firstOrNull()?.toByteArray()
                }
            } else {
                val info = context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                )
                info.signatures?.firstOrNull()?.toByteArray()
            }
            if (pkgBytes == null) return "Unavailable"
            val digest = MessageDigest.getInstance("SHA-1").digest(pkgBytes)
            digest.joinToString(":") { "%02X".format(it) }
        } catch (_: Exception) {
            "Unavailable"
        }
    }
}
