package com.goldcd.audiobookdrive.drive

import com.goldcd.audiobookdrive.m4b.ByteRangeSource
import com.goldcd.audiobookdrive.model.DriveFolderItem
import kotlinx.coroutines.Dispatchers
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
private data class DriveFileDto(
    val id: String,
    val name: String,
    val mimeType: String = "",
    val size: String? = null,
    val createdTime: String? = null,
    val modifiedTime: String? = null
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
 * - Folder browsing & new folder creation
 * - Recursive M4B discovery across subfolders
 * - HTTP Range partial reads for lightweight remote M4B metadata & chapter extraction
 * - Resumable/atomic local file downloads (strictly read-only against remote .m4b files!)
 * - App-created JSON sync backup/restore (audiobookdrive_state.json & audiobookdrive_catalog.json)
 */
class GoogleDriveClient(private val authManager: GoogleAuthManager) {

    companion object {
        private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val SYNC_BACKUP_FOLDER_NAME = "Audiobook Drive Sync"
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

    suspend fun listFolders(parentId: String = "root"): List<DriveFolderItem> {
        val escapedParent = escapeDriveQueryValue(parentId)
        val query = "'$escapedParent' in parents and mimeType = '$FOLDER_MIME' and trashed = false"
        val items = fetchAllFiles(
            query = query,
            fields = "nextPageToken,files(id,name,mimeType,modifiedTime)",
            orderBy = "name_natural"
        )
        return items.map {
            DriveFolderItem(
                id = it.id,
                name = it.name,
                modifiedEpochMs = parseIsoEpochMs(it.modifiedTime)
            )
        }
    }

    suspend fun createFolder(name: String, parentId: String = "root"): DriveFolderItem {
        val escapedName = name.replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedParent = parentId.replace("\\", "\\\\").replace("\"", "\\\"")
        val payload = """{"name":"$escapedName","mimeType":"$FOLDER_MIME","parents":["$escapedParent"]}"""
        val url = "$DRIVE_API_BASE/files?fields=id,name,modifiedTime"
        return executeAuthed { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }.use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Failed to create folder (${resp.code}): $body")
            }
            val dto = json.decodeFromString<DriveFileDto>(body)
            DriveFolderItem(id = dto.id, name = dto.name, modifiedEpochMs = parseIsoEpochMs(dto.modifiedTime))
        }
    }

    /**
     * Recursively traverses [rootFolderId] and all nested subfolders to find every `.m4b` file.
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
                fields = "nextPageToken,files(id,name,mimeType,size,createdTime,modifiedTime)"
            )

            for (child in children) {
                val childRelPath = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                when {
                    child.mimeType == FOLDER_MIME -> {
                        if (child.name != SYNC_BACKUP_FOLDER_NAME) {
                            queue.add(child.id to childRelPath)
                        }
                    }
                    child.name.endsWith(".m4b", ignoreCase = true) -> {
                        val size = child.size?.toLongOrNull() ?: 0L
                        val addedMs = parseIsoEpochMs(child.createdTime ?: child.modifiedTime)
                        results += DriveM4bFile(
                            id = child.id,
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

    fun createRangeSource(fileId: String, totalSize: Long): ByteRangeSource {
        return object : ByteRangeSource {
            override val totalSize: Long = totalSize

            override suspend fun readRange(offset: Long, length: Int): ByteArray {
                if (offset < 0 || offset >= totalSize || length <= 0) return ByteArray(0)
                val endInclusive = (offset + length - 1L).coerceAtMost(totalSize - 1L)
                val url = "$DRIVE_API_BASE/files/$fileId?alt=media"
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
            }
        }
    }

    /**
     * Streams a remote `.m4b` file from Google Drive to a temporary `.part` file and atomically
     * renames it on completion. Never modifies or deletes remote Drive files.
     */
    suspend fun downloadM4bFile(
        fileId: String,
        destFile: File,
        expectedBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ) {
        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, "${destFile.name}.part")
        if (tempFile.exists()) tempFile.delete()

        val url = "$DRIVE_API_BASE/files/$fileId?alt=media"
        try {
            executeAuthed { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            }.use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Download failed with HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IOException("Empty response body from Google Drive")
                val total = body.contentLength().takeIf { it > 0 } ?: expectedBytes

                withContext(Dispatchers.IO) {
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buf = ByteArray(64 * 1024)
                            var downloaded = 0L
                            var lastReported = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (downloaded - lastReported >= 128 * 1024 || downloaded == total) {
                                    lastReported = downloaded
                                    onProgress(downloaded, total)
                                }
                            }
                            output.fd.sync()
                        }
                    }
                }
            }

            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    /**
     * Reads an app-created JSON sync file (e.g. `audiobookdrive_state.json` or `audiobookdrive_catalog.json`),
     * searching inside [preferredFolderId] first and falling back to the app's `Audiobook Drive Sync` Drive folder.
     */
    suspend fun readSyncJson(preferredFolderId: String?, fileName: String): String? {
        val existingId = findSyncFileId(preferredFolderId, fileName) ?: return null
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
     * Creates or updates an app-created JSON sync file on Google Drive using `drive.file` permission.
     * If [preferredFolderId] is a pre-existing user folder where `drive.file` restricts child creation,
     * automatically falls back to an app-created `Audiobook Drive Sync` folder in Drive.
     */
    suspend fun writeSyncJson(preferredFolderId: String?, fileName: String, jsonContent: String) {
        val existingId = findSyncFileId(preferredFolderId, fileName)
        if (existingId != null) {
            updateMultipartJsonFile(existingId, jsonContent)
            return
        }

        // Try creating inside preferredFolderId first; fall back to dedicated app-created sync folder
        if (!preferredFolderId.isNullOrBlank()) {
            val createdInLibrary = runCatching {
                createMultipartJsonFile(fileName, preferredFolderId, jsonContent)
            }.isSuccess
            if (createdInLibrary) return
        }

        val syncFolderId = getOrCreateAppSyncFolderId()
        createMultipartJsonFile(fileName, syncFolderId, jsonContent)
    }

    private suspend fun findSyncFileId(preferredFolderId: String?, fileName: String): String? {
        val escapedName = escapeDriveQueryValue(fileName)
        if (!preferredFolderId.isNullOrBlank()) {
            val escapedFolder = escapeDriveQueryValue(preferredFolderId)
            val inLib = fetchAllFiles(
                query = "name = '$escapedName' and '$escapedFolder' in parents and trashed = false",
                fields = "files(id,name,modifiedTime)",
                orderBy = "modifiedTime desc"
            )
            inLib.firstOrNull()?.let { return it.id }
        }
        val anywhere = fetchAllFiles(
            query = "name = '$escapedName' and trashed = false",
            fields = "files(id,name,modifiedTime)",
            orderBy = "modifiedTime desc"
        )
        return anywhere.firstOrNull()?.id
    }

    private suspend fun getOrCreateAppSyncFolderId(): String {
        val escaped = escapeDriveQueryValue(SYNC_BACKUP_FOLDER_NAME)
        val existing = fetchAllFiles(
            query = "name = '$escaped' and mimeType = '$FOLDER_MIME' and trashed = false",
            fields = "files(id,name)"
        )
        existing.firstOrNull()?.let { return it.id }
        return createFolder(SYNC_BACKUP_FOLDER_NAME, "root").id
    }

    private suspend fun createMultipartJsonFile(fileName: String, parentId: String, jsonContent: String) {
        val escapedName = fileName.replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedParent = parentId.replace("\\", "\\\\").replace("\"", "\\\"")
        val metadataJson = """{"name":"$escapedName","mimeType":"application/json","parents":["$escapedParent"]}"""

        val multipart = MultipartBody.Builder("audiobookdrive_boundary_${System.currentTimeMillis()}")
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
                throw IOException("Failed to create sync file $fileName (${resp.code}): ${resp.body?.string()}")
            }
        }
    }

    private suspend fun updateMultipartJsonFile(fileId: String, jsonContent: String) {
        val url = "$DRIVE_UPLOAD_BASE/files/$fileId?uploadType=media"
        executeAuthed { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .patch(jsonContent.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }.use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Failed to update sync file $fileId (${resp.code}): ${resp.body?.string()}")
            }
        }
    }

    private suspend fun fetchAllFiles(
        query: String,
        fields: String,
        orderBy: String? = null
    ): List<DriveFileDto> {
        val all = mutableListOf<DriveFileDto>()
        var pageToken: String? = null
        do {
            val urlBuilder = "$DRIVE_API_BASE/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", fields)
                .addQueryParameter("pageSize", "200")
                .addQueryParameter("spaces", "drive")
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
