package com.goldcd.audiobookdrive.drive

import com.goldcd.audiobookdrive.m4b.ByteRangeSource
import com.goldcd.audiobookdrive.model.DriveFolderItem
import com.goldcd.audiobookdrive.multiformat.BookFolderClusterer
import com.goldcd.audiobookdrive.multiformat.DriveScannedNode
import com.goldcd.audiobookdrive.multiformat.ScannedNodeKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class DriveM4bFile(
    val id: String,
    val name: String,
    val relativePath: String,
    val sizeBytes: Long,
    val dateAddedEpochMs: Long
)

@Serializable
private data class DriveFileListResponse(
    val nextPageToken: String? = null,
    val files: List<DriveFileDto> = emptyList()
)

@Serializable
private data class DriveShortcutDetailsDto(
    val targetId: String? = null,
    val targetMimeType: String? = null
)

@Serializable
private data class DriveFileDto(
    val id: String,
    val name: String,
    val mimeType: String = "",
    val size: String? = null,
    val createdTime: String? = null,
    val modifiedTime: String? = null,
    val shared: Boolean? = null,
    val ownedByMe: Boolean? = null,
    val owners: List<DriveUserDto> = emptyList(),
    val sharingUser: DriveUserDto? = null,
    val shortcutDetails: DriveShortcutDetailsDto? = null
)

@Serializable
private data class DriveAboutResponse(
    val user: DriveUserDto? = null
)

@Serializable
private data class DriveUserDto(
    val emailAddress: String? = null,
    val displayName: String? = null
)

/**
 * Direct coroutine-native Google Drive REST API v3 client supporting:
 * - Strictly read-only folder browsing ("My Drive", "Shared with me", shortcuts, and pasted share URLs)
 * - Recursive M4B discovery across subfolders & folder shortcuts
 * - HTTP Range partial reads for lightweight remote M4B metadata & chapter extraction
 * - Resumable/atomic local file downloads
 * - Hidden `appDataFolder` storage for private config, library mounts, listening progress, and catalog caches
 */
class GoogleDriveClient(private val authManager: GoogleAuthManager) {

    companion object {
        private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val SHORTCUT_MIME = "application/vnd.google-apps.shortcut"
        private const val SPACE_DRIVE = "drive"
        private const val SPACE_APP_DATA = "appDataFolder"
        private const val LEGACY_SYNC_BACKUP_FOLDER_NAME = "Audiobook Drive Sync"

        private const val FOLDER_FIELDS =
            "id,name,mimeType,modifiedTime,shared,ownedByMe,owners(displayName,emailAddress),sharingUser(displayName,emailAddress),shortcutDetails(targetId,targetMimeType)"

        /**
         * Extracts a Google Drive Folder ID from a pasted Drive URL or raw ID string.
         */
        fun extractFolderIdFromInput(rawInput: String): String? {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) return null

            // Match /folders/<ID>
            Regex("""/folders/([A-Za-z0-9_-]{10,})""").find(trimmed)?.groupValues?.getOrNull(1)?.let {
                return it
            }
            // Match ?id=<ID> or &id=<ID>
            Regex("""[?&]id=([A-Za-z0-9_-]{10,})""").find(trimmed)?.groupValues?.getOrNull(1)?.let {
                return it
            }
            // Match raw Drive ID
            if (trimmed.matches(Regex("""^[A-Za-z0-9_-]{10,}$"""))) {
                return trimmed
            }
            return null
        }

        /**
         * Builds a friendly default display label for a mounted folder using owner/sharer info if available.
         */
        fun suggestLibraryDisplayName(
            folder: DriveFolderItem,
            folderPath: String,
            signedInEmail: String?
        ): String {
            val baseFolder = folder.name.ifBlank { "Audiobooks" }
            val ownerName = folder.ownerName?.trim()?.takeIf { it.isNotEmpty() }
            val ownerEmail = folder.ownerEmail?.trim()?.takeIf { it.isNotEmpty() }
            val isOwnedByOther = when {
                !signedInEmail.isNullOrBlank() && !ownerEmail.isNullOrBlank() ->
                    !ownerEmail.equals(signedInEmail, ignoreCase = true)
                else -> folder.isShared && ownerName != null
            }

            if (isOwnedByOther && ownerName != null) {
                val genericNames = setOf("audiobooks", "audiobook", "books", "m4b", "media", "library")
                return if (baseFolder.lowercase() in genericNames) {
                    "$ownerName's $baseFolder"
                } else {
                    "$ownerName — $baseFolder"
                }
            }
            if (baseFolder.equals("My Drive", ignoreCase = true)) {
                return "My Drive"
            }
            return baseFolder
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private suspend fun executeAuthed(buildRequest: (token: String) -> Request): okhttp3.Response {
        return withContext(Dispatchers.IO) {
            val token = authManager.getValidAccessToken(forceRefresh = false)
                ?: throw IOException("Not signed into Google Drive.")
            var response = httpClient.newCall(buildRequest(token)).execute()
            if (response.code == 401) {
                response.close()
                val refreshed = authManager.getValidAccessToken(forceRefresh = true)
                    ?: throw IOException("Google Drive session expired. Please sign in again.")
                response = httpClient.newCall(buildRequest(refreshed)).execute()
            }
            response
        }
    }

    suspend fun fetchSignedInEmail(): String? {
        val url = "$DRIVE_API_BASE/about".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "user(emailAddress,displayName)")
            .build()
        return executeAuthed { token ->
            Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        }.use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string() ?: return@use null
            json.decodeFromString<DriveAboutResponse>(body).user?.emailAddress
        }
    }

    /**
     * Lists subfolders inside [parentId] (including shortcuts pointing to folders).
     */
    suspend fun listFolders(parentId: String = "root"): List<DriveFolderItem> {
        val escapedParent = escapeDriveQueryValue(parentId)
        val query = "'$escapedParent' in parents and " +
            "(mimeType = '$FOLDER_MIME' or (mimeType = '$SHORTCUT_MIME' and shortcutDetails.targetMimeType = '$FOLDER_MIME')) and " +
            "trashed = false"
        val items = fetchAllFiles(
            query = query,
            fields = "nextPageToken,files($FOLDER_FIELDS)",
            orderBy = "name_natural",
            space = SPACE_DRIVE
        )
        return items.mapNotNull { dtoToFolderItem(it, defaultShared = false) }
    }

    /**
     * Lists top-level folders shared directly with the signed-in user ("Shared with me").
     */
    suspend fun listSharedWithMeFolders(): List<DriveFolderItem> {
        val query = "sharedWithMe = true and " +
            "(mimeType = '$FOLDER_MIME' or (mimeType = '$SHORTCUT_MIME' and shortcutDetails.targetMimeType = '$FOLDER_MIME')) and " +
            "trashed = false"
        val items = fetchAllFiles(
            query = query,
            fields = "nextPageToken,files($FOLDER_FIELDS)",
            orderBy = "sharedWithMeTime desc",
            space = SPACE_DRIVE
        )
        return items.mapNotNull { dtoToFolderItem(it, defaultShared = true) }
    }

    /**
     * Resolves a folder (or folder shortcut) by Drive Folder ID or pasted share URL.
     */
    suspend fun resolveFolderFromLinkOrId(rawInput: String): DriveFolderItem {
        val folderId = extractFolderIdFromInput(rawInput)
            ?: throw IOException("Could not find a valid Google Drive folder ID in that link.")
        val dto = getFileMetadataDto(folderId)
        if (dto.mimeType == SHORTCUT_MIME) {
            val targetId = dto.shortcutDetails?.targetId
            if (dto.shortcutDetails?.targetMimeType == FOLDER_MIME && !targetId.isNullOrBlank()) {
                val targetDto = runCatching { getFileMetadataDto(targetId) }.getOrNull()
                if (targetDto != null) {
                    return dtoToFolderItem(targetDto, defaultShared = true)
                        ?: throw IOException("Target shortcut is not a valid folder.")
                }
            }
            throw IOException("\"${dto.name}\" is not a Google Drive folder.")
        }
        if (dto.mimeType != FOLDER_MIME) {
            throw IOException("\"${dto.name}\" is a file, not a Google Drive folder.")
        }
        return dtoToFolderItem(dto, defaultShared = dto.ownedByMe == false)
            ?: throw IOException("Unable to read folder details.")
    }

    private suspend fun getFileMetadataDto(fileId: String): DriveFileDto {
        val url = "$DRIVE_API_BASE/files/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("supportsAllDrives", "true")
            .addQueryParameter("fields", FOLDER_FIELDS)
            .build()
        return executeAuthed { token ->
            Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        }.use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val hint = if (resp.code == 404 || resp.code == 403) {
                    "Folder not found or you don't have permission to view it with this Google account."
                } else {
                    "Drive API error (${resp.code}): $body"
                }
                throw IOException(hint)
            }
            json.decodeFromString<DriveFileDto>(body)
        }
    }

    private fun dtoToFolderItem(dto: DriveFileDto, defaultShared: Boolean): DriveFolderItem? {
        val resolvedId = when {
            dto.mimeType == FOLDER_MIME -> dto.id
            dto.mimeType == SHORTCUT_MIME && dto.shortcutDetails?.targetMimeType == FOLDER_MIME ->
                dto.shortcutDetails.targetId ?: return null
            else -> return null
        }
        val primaryOwner = dto.owners.firstOrNull()
        val ownerName = primaryOwner?.displayName?.takeIf { it.isNotBlank() }
            ?: dto.sharingUser?.displayName?.takeIf { it.isNotBlank() }
        val ownerEmail = primaryOwner?.emailAddress?.takeIf { it.isNotBlank() }
            ?: dto.sharingUser?.emailAddress?.takeIf { it.isNotBlank() }
        val isShared = defaultShared || (dto.ownedByMe == false) || (dto.sharingUser != null)

        return DriveFolderItem(
            id = resolvedId,
            name = dto.name,
            modifiedEpochMs = parseIsoEpochMs(dto.modifiedTime),
            ownerName = ownerName,
            ownerEmail = ownerEmail,
            isShared = isShared
        )
    }

    /**
     * Recursively traverses [rootFolderId] and all nested subfolders (including folder shortcuts)
     * to find every `.m4b` file. Strictly read-only.
     */
    suspend fun listM4bFilesRecursive(rootFolderId: String): List<DriveM4bFile> {
        val results = mutableListOf<DriveM4bFile>()
        val queue = ArrayDeque<Pair<String, String>>() // folderId to relativePrefix
        val visited = HashSet<String>()
        queue.add(rootFolderId to "")

        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (folderId, prefix) = queue.removeFirst()
            if (!visited.add(folderId)) continue

            val escapedFolder = escapeDriveQueryValue(folderId)
            val query = "'$escapedFolder' in parents and trashed = false"
            val children = fetchAllFiles(
                query = query,
                fields = "nextPageToken,files(id,name,mimeType,size,createdTime,modifiedTime,shortcutDetails(targetId,targetMimeType))",
                space = SPACE_DRIVE
            )

            for (child in children) {
                val childRelPath = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                when {
                    child.mimeType == FOLDER_MIME -> {
                        if (child.name != LEGACY_SYNC_BACKUP_FOLDER_NAME) {
                            queue.add(child.id to childRelPath)
                        }
                    }
                    child.mimeType == SHORTCUT_MIME &&
                        child.shortcutDetails?.targetMimeType == FOLDER_MIME &&
                        !child.shortcutDetails.targetId.isNullOrBlank() -> {
                        queue.add(child.shortcutDetails.targetId to childRelPath)
                    }
                    child.name.endsWith(".m4b", ignoreCase = true) -> {
                        val targetId = if (child.mimeType == SHORTCUT_MIME) {
                            child.shortcutDetails?.targetId ?: continue
                        } else {
                            child.id
                        }
                        val size = child.size?.toLongOrNull() ?: 0L
                        val addedMs = parseIsoEpochMs(child.createdTime ?: child.modifiedTime)
                        results += DriveM4bFile(
                            id = targetId,
                            name = child.name,
                            relativePath = childRelPath,
                            sizeBytes = size,
                            dateAddedEpochMs = if (addedMs > 0) addedMs else System.currentTimeMillis()
                        )
                    }
                }
            }
        }
        return results
    }

    /**
     * Single-pass read-only traversal returning raw folders, audio files (`.m4b`, `.m4a`, `.mp3`),
     * cover images, and `.nfo` sidecars for isolated clustering in `BookFolderClusterer`.
     */
    suspend fun listLibraryNodesRecursive(rootFolderId: String): List<DriveScannedNode> {
        val results = mutableListOf<DriveScannedNode>()
        val queue = ArrayDeque<Pair<String, String>>() // folderId to relativePrefix
        val visited = HashSet<String>()
        queue.add(rootFolderId to "")

        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (folderId, prefix) = queue.removeFirst()
            if (!visited.add(folderId)) continue

            val escapedFolder = escapeDriveQueryValue(folderId)
            val query = "'$escapedFolder' in parents and trashed = false"
            val children = fetchAllFiles(
                query = query,
                fields = "nextPageToken,files(id,name,mimeType,size,createdTime,modifiedTime,shortcutDetails(targetId,targetMimeType))",
                space = SPACE_DRIVE
            )

            for (child in children) {
                val childRelPath = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                val addedMs = parseIsoEpochMs(child.createdTime ?: child.modifiedTime)
                    .let { if (it > 0L) it else System.currentTimeMillis() }

                when {
                    child.mimeType == FOLDER_MIME -> {
                        if (child.name != LEGACY_SYNC_BACKUP_FOLDER_NAME) {
                            results += DriveScannedNode(
                                id = child.id,
                                parentFolderId = folderId,
                                name = child.name,
                                relativePath = childRelPath,
                                kind = ScannedNodeKind.FOLDER,
                                dateAddedEpochMs = addedMs
                            )
                            queue.add(child.id to childRelPath)
                        }
                    }

                    child.mimeType == SHORTCUT_MIME &&
                        child.shortcutDetails?.targetMimeType == FOLDER_MIME &&
                        !child.shortcutDetails.targetId.isNullOrBlank() -> {
                        val targetFolderId = child.shortcutDetails.targetId
                        results += DriveScannedNode(
                            id = targetFolderId,
                            parentFolderId = folderId,
                            name = child.name,
                            relativePath = childRelPath,
                            kind = ScannedNodeKind.FOLDER,
                            dateAddedEpochMs = addedMs
                        )
                        queue.add(targetFolderId to childRelPath)
                    }

                    else -> {
                        val kind = BookFolderClusterer.classifyFileName(child.name) ?: continue
                        val targetId = if (child.mimeType == SHORTCUT_MIME) {
                            child.shortcutDetails?.targetId ?: continue
                        } else {
                            child.id
                        }
                        val size = child.size?.toLongOrNull() ?: 0L
                        results += DriveScannedNode(
                            id = targetId,
                            parentFolderId = folderId,
                            name = child.name,
                            relativePath = childRelPath,
                            kind = kind,
                            sizeBytes = size,
                            dateAddedEpochMs = addedMs
                        )
                    }
                }
            }
        }
        return results
    }

    fun createRangeSource(fileId: String, totalSize: Long): ByteRangeSource {
        return object : ByteRangeSource {
            override val totalSize: Long = totalSize

            override suspend fun readRange(offset: Long, length: Int): ByteArray {
                if (offset < 0 || offset >= totalSize || length <= 0) return ByteArray(0)
                val endInclusive = (offset + length - 1L).coerceAtMost(totalSize - 1L)
                val url = "$DRIVE_API_BASE/files/$fileId?alt=media&supportsAllDrives=true"
                var attempt = 0
                val maxAttempts = 3
                while (true) {
                    coroutineContext.ensureActive()
                    try {
                        return executeAuthed { token ->
                            Request.Builder()
                                .url(url)
                                .header("Authorization", "Bearer $token")
                                .header("Range", "bytes=$offset-$endInclusive")
                                .get()
                                .build()
                        }.use { resp ->
                            if (!resp.isSuccessful && resp.code != 206) {
                                throw IOException("Range read failed (${resp.code}) for $fileId")
                            }
                            resp.body?.bytes() ?: ByteArray(0)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        attempt++
                        if (attempt >= maxAttempts) throw e
                        delay(500L * attempt)
                    }
                }
            }
        }
    }

    /**
     * Streams a remote `.m4b` file from Google Drive to a temporary `.part` file with automatic
     * HTTP `Range` resumption across transient network drops, and atomically renames it on
     * completion. Never modifies or deletes remote Drive files.
     */
    suspend fun downloadM4bFile(
        fileId: String,
        destFile: File,
        expectedBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, "${destFile.name}.part")
        if (expectedBytes > 0L && tempFile.exists() && tempFile.length() > expectedBytes) {
            tempFile.delete()
        }

        val url = "$DRIVE_API_BASE/files/$fileId?alt=media&supportsAllDrives=true"
        val maxAttempts = 3
        var attempt = 0

        try {
            while (true) {
                coroutineContext.ensureActive()
                val existingBytes = if (tempFile.exists()) tempFile.length().coerceAtLeast(0L) else 0L
                if (expectedBytes > 0L && existingBytes == expectedBytes) {
                    onProgress(existingBytes, expectedBytes)
                    break
                }

                try {
                    executeAuthed { token ->
                        val reqBuilder = Request.Builder()
                            .url(url)
                            .header("Authorization", "Bearer $token")
                            .get()
                        if (existingBytes > 0L) {
                            reqBuilder.header("Range", "bytes=$existingBytes-")
                        }
                        reqBuilder.build()
                    }.use { resp ->
                        // HTTP 416 means local .part was already complete or stale; reset and retry once
                        if (resp.code == 416 && existingBytes > 0L) {
                            tempFile.delete()
                            throw IOException("Resetting stale partial download range")
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            throw IOException("Download failed with HTTP ${resp.code}")
                        }

                        val isPartialAppend = resp.code == 206 && existingBytes > 0L
                        val startOffset = if (isPartialAppend) existingBytes else 0L
                        val body = resp.body ?: throw IOException("Empty response body from Google Drive")
                        val remainingLen = body.contentLength()
                        val total = when {
                            remainingLen > 0L -> startOffset + remainingLen
                            expectedBytes > 0L -> expectedBytes
                            else -> 0L
                        }

                        withContext(Dispatchers.IO) {
                            body.byteStream().use { input ->
                                FileOutputStream(tempFile, isPartialAppend).use { output ->
                                    val buf = ByteArray(64 * 1024)
                                    var downloaded = startOffset
                                    var lastReported = startOffset
                                    if (startOffset > 0L && total > 0L) {
                                        onProgress(downloaded, total)
                                    }
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        val read = input.read(buf)
                                        if (read == -1) break
                                        output.write(buf, 0, read)
                                        downloaded += read
                                        if (downloaded - lastReported >= 128 * 1024 || (total > 0L && downloaded >= total)) {
                                            lastReported = downloaded
                                            onProgress(downloaded, total)
                                        }
                                    }
                                    output.fd.sync()
                                }
                            }
                        }
                    }
                    break // Download completed cleanly!
                } catch (e: CancellationException) {
                    // Explicit user cancellation / toggle-off cleans up the partial file
                    tempFile.delete()
                    throw e
                } catch (e: Exception) {
                    attempt++
                    if (attempt >= maxAttempts) {
                        // Leave tempFile intact on disk so a future retry can resume from downloaded bytes!
                        throw e
                    }
                    delay(1_200L * attempt)
                }
            }

            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        }
    }

    // --- Hidden `appDataFolder` JSON Storage ---

    /**
     * Reads a JSON file from Google Drive's private `appDataFolder` (invisible in My Drive).
     */
    suspend fun readAppDataJson(fileName: String): String? {
        val existingId = findAppDataFileId(fileName) ?: return null
        val url = "$DRIVE_API_BASE/files/$existingId?alt=media"
        return executeAuthed { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }.use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }

    /**
     * Creates or updates a JSON file strictly inside Google Drive's private `appDataFolder`.
     */
    suspend fun writeAppDataJson(fileName: String, jsonContent: String) {
        val existingId = findAppDataFileId(fileName)
        if (existingId != null) {
            updateJsonFile(existingId, jsonContent)
        } else {
            createAppDataJsonFile(fileName, jsonContent)
        }
    }

    /**
     * Read-only one-time fallback check for legacy v1 `audiobookdrive_state.json` stored in My Drive,
     * used only when `appDataFolder` has no state file yet during an upgrade/reinstall.
     */
    suspend fun readLegacyMyDriveJsonOnce(fileName: String): String? {
        val escapedName = escapeDriveQueryValue(fileName)
        val matches = runCatching {
            fetchAllFiles(
                query = "name = '$escapedName' and trashed = false",
                fields = "files(id,name,modifiedTime,ownedByMe)",
                orderBy = "modifiedTime desc",
                space = SPACE_DRIVE
            )
        }.getOrNull().orEmpty()
        // Only migrate from a file owned by the signed-in user (never from someone else's shared folder!)
        val ownedMatch = matches.firstOrNull { it.ownedByMe != false } ?: return null
        val url = "$DRIVE_API_BASE/files/${ownedMatch.id}?alt=media"
        return executeAuthed { token ->
            Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        }.use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }

    private suspend fun findAppDataFileId(fileName: String): String? {
        val escapedName = escapeDriveQueryValue(fileName)
        val files = fetchAllFiles(
            query = "name = '$escapedName' and trashed = false",
            fields = "files(id,name,modifiedTime)",
            orderBy = "modifiedTime desc",
            space = SPACE_APP_DATA
        )
        return files.firstOrNull()?.id
    }

    private suspend fun createAppDataJsonFile(fileName: String, jsonContent: String) {
        val escapedName = fileName.replace("\\", "\\\\").replace("\"", "\\\"")
        val metadataJson = """{"name":"$escapedName","mimeType":"application/json","parents":["$SPACE_APP_DATA"]}"""

        val multipart = MultipartBody.Builder("audiobookdrive_appdata_${System.currentTimeMillis()}")
            .setType("multipart/related".toMediaType())
            .addPart(metadataJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addPart(jsonContent.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val url = "$DRIVE_UPLOAD_BASE/files?uploadType=multipart&fields=id"
        executeAuthed { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(multipart)
                .build()
        }.use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Failed to create appData file $fileName (${resp.code}): ${resp.body?.string()}")
            }
        }
    }

    private suspend fun updateJsonFile(fileId: String, jsonContent: String) {
        val url = "$DRIVE_UPLOAD_BASE/files/$fileId?uploadType=media"
        executeAuthed { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .patch(jsonContent.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }.use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Failed to update appData file $fileId (${resp.code}): ${resp.body?.string()}")
            }
        }
    }

    private suspend fun fetchAllFiles(
        query: String,
        fields: String,
        orderBy: String? = null,
        space: String = SPACE_DRIVE
    ): List<DriveFileDto> {
        val all = mutableListOf<DriveFileDto>()
        var pageToken: String? = null
        do {
            val urlBuilder = "$DRIVE_API_BASE/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", fields)
                .addQueryParameter("pageSize", "200")
                .addQueryParameter("spaces", space)
            if (space == SPACE_DRIVE) {
                urlBuilder.addQueryParameter("supportsAllDrives", "true")
                urlBuilder.addQueryParameter("includeItemsFromAllDrives", "true")
            }
            if (!orderBy.isNullOrBlank()) {
                urlBuilder.addQueryParameter("orderBy", orderBy)
            }
            if (!pageToken.isNullOrBlank()) {
                urlBuilder.addQueryParameter("pageToken", pageToken)
            }

            val parsedPage = executeAuthed { token ->
                Request.Builder()
                    .url(urlBuilder.build())
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            }.use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Drive API error (${resp.code}): $body")
                }
                json.decodeFromString<DriveFileListResponse>(body)
            }

            all += parsedPage.files
            pageToken = parsedPage.nextPageToken
        } while (!pageToken.isNullOrBlank())
        return all
    }

    private fun escapeDriveQueryValue(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private fun parseIsoEpochMs(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
    }
}
