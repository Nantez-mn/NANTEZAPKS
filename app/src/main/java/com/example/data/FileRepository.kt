package com.example.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import com.example.data.local.CachedFileDao
import com.example.data.local.CachedFileEntity
import com.example.data.local.ConversionHistoryDao
import com.example.data.local.ConversionRecordEntity
import com.example.data.local.UserPreferencesRepository
import com.example.model.FileCategory
import com.example.model.FileOrigin
import com.example.model.FolderItem
import com.example.model.ManagedFile
import com.example.model.StorageStats
import com.example.util.FileUtils
import com.example.util.StoragePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

class FileRepository(
    private val context: Context,
    private val cachedFileDao: CachedFileDao,
    private val conversionHistoryDao: ConversionHistoryDao,
    private val prefsRepository: UserPreferencesRepository
) {

    val vaultRoot: File by lazy {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        File(base, "VioletVault").apply {
            if (!exists()) mkdirs()
            listOf("Downloads", "Documents", "Converted", "Images", "Audio", "Videos", "Archives").forEach { sub ->
                File(this, sub).apply { if (!exists()) mkdirs() }
            }
        }
    }

    val safeVaultDir: File by lazy {
        File(context.filesDir, "safe_vault").apply { if (!exists()) mkdirs() }
    }

    fun getPrimaryStorageRoot(): File {
        return if (StoragePermissions.hasAllFilesAccess(context)) {
            Environment.getExternalStorageDirectory()
        } else {
            vaultRoot
        }
    }

    val convertedDir: File
        get() {
            return if (StoragePermissions.hasAllFilesAccess(context)) {
                File(Environment.getExternalStorageDirectory(), "VioletFiles/Converted").apply {
                    if (!exists()) mkdirs()
                }
            } else {
                File(vaultRoot, "Converted").apply { if (!exists()) mkdirs() }
            }
        }

    val allFilesFlow: Flow<List<ManagedFile>> = cachedFileDao.observeAllFiles().map { list ->
        list.map { it.toDomain() }
    }

    val recentConversionsFlow: Flow<List<ConversionRecordEntity>> = conversionHistoryDao.observeRecentConversions()

    fun getStorageStats(indexedBytes: Long): StorageStats {
        val root = getPrimaryStorageRoot()
        val statFs = StatFs(root.absolutePath)
        return StorageStats(
            totalBytes = statFs.totalBytes,
            freeBytes = statFs.availableBytes,
            indexedBytes = indexedBytes
        )
    }

    /**
     * Background automatic scan:
     * 1. Queries MediaStore API for Images, Videos, Audio.
     * 2. Uses direct java.io.File traversal for Documents, Downloads, ZIPs, and internal storage directories.
     * Only runs on startup / permission grant / explicit manual refresh — NEVER on file delete.
     */
    suspend fun performBackgroundScan(): Int = withContext(Dispatchers.IO) {
        val previousSnapshot = cachedFileDao.getAllSnapshot().associateBy { it.id }
        val starredIds = previousSnapshot.filterValues { it.isStarred }.keys

        val discoveredMap = LinkedHashMap<String, CachedFileEntity>()

        // 1. MediaStore scan for Images, Videos, Audio
        scanMediaStoreCollection(
            collectionUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            category = FileCategory.IMAGES,
            starredIds = starredIds,
            out = discoveredMap
        )
        scanMediaStoreCollection(
            collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            category = FileCategory.VIDEOS,
            starredIds = starredIds,
            out = discoveredMap
        )
        scanMediaStoreCollection(
            collectionUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            category = FileCategory.AUDIO,
            starredIds = starredIds,
            out = discoveredMap
        )

        // 2. Direct File API traversal for Documents, Downloads, ZIPs, and device folders
        if (StoragePermissions.hasAllFilesAccess(context)) {
            val externalRoot = Environment.getExternalStorageDirectory()
            traverseExternalDirectory(
                dir = externalRoot,
                root = externalRoot,
                starredIds = starredIds,
                out = discoveredMap
            )
        }

        // 3. Also scan app-private vaultRoot & Safe Folder
        traverseAppVaultDirectory(
            dir = vaultRoot,
            root = vaultRoot,
            origin = FileOrigin.APP_VAULT,
            isSafe = false,
            starredIds = starredIds,
            out = discoveredMap
        )
        traverseAppVaultDirectory(
            dir = safeVaultDir,
            root = safeVaultDir,
            origin = FileOrigin.SAFE_FOLDER,
            isSafe = true,
            starredIds = starredIds,
            out = discoveredMap
        )

        val entries = discoveredMap.values.toList()
        cachedFileDao.clearNonSafeFiles()
        if (entries.isNotEmpty()) {
            // Upsert in chunks to stay well under SQLite bind limits
            entries.chunked(400).forEach { chunk ->
                cachedFileDao.upsertAll(chunk)
            }
        }
        prefsRepository.markScanCompleted(System.currentTimeMillis())
        entries.size
    }

    /**
     * Surgical delete: removes file(s) from disk / MediaStore and deletes ONLY their rows from Room.
     * ZERO full-storage rescan!
     */
    suspend fun deleteFilesWithoutRescan(files: List<ManagedFile>): Int = withContext(Dispatchers.IO) {
        if (files.isEmpty()) return@withContext 0
        val deletedIds = mutableListOf<String>()

        for (file in files) {
            val removed = deletePhysicalFile(file)
            if (removed) {
                deletedIds.add(file.id)
            }
        }

        if (deletedIds.isNotEmpty()) {
            cachedFileDao.deleteByIds(deletedIds)
        }
        deletedIds.size
    }

    private fun deletePhysicalFile(file: ManagedFile): Boolean {
        return try {
            var fileDeleted = true
            val diskPath = when {
                !file.id.startsWith("content://") -> file.id
                !file.uriString.startsWith("content://") -> file.uriString.removePrefix("file://")
                else -> null
            }

            if (diskPath != null) {
                val target = File(diskPath)
                if (target.exists()) {
                    fileDeleted = target.delete()
                }
            }

            // Also remove MediaStore row if backed by MediaStore
            if (file.mediaContentUri.startsWith("content://")) {
                runCatching {
                    context.contentResolver.delete(Uri.parse(file.mediaContentUri), null, null)
                }
            } else if (file.uriString.startsWith("content://")) {
                val count = runCatching {
                    context.contentResolver.delete(Uri.parse(file.uriString), null, null)
                }.getOrDefault(0)
                if (diskPath == null) fileDeleted = count > 0
            }

            fileDeleted
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Called by FileObserver on CREATE / CLOSE_WRITE / MOVED_TO for a single file.
     * Indexes ONLY that single item with zero full rescan.
     */
    suspend fun upsertSingleFileFromPath(file: File) = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || file.name.startsWith(".")) return@withContext
        if (isIgnoredSystemPath(file.absolutePath)) return@withContext

        val existing = cachedFileDao.getById(file.absolutePath)
        val root = getPrimaryStorageRoot()
        val entity = buildEntityFromFile(
            file = file,
            root = if (file.absolutePath.startsWith(root.absolutePath)) root else vaultRoot,
            origin = if (file.absolutePath.startsWith(vaultRoot.absolutePath)) FileOrigin.APP_VAULT else FileOrigin.EXTERNAL_STORAGE,
            isSafe = false,
            isStarred = existing?.isStarred ?: false,
            existingMediaUri = existing?.mediaContentUri ?: ""
        )
        cachedFileDao.upsert(entity)
    }

    /**
     * Called by FileObserver on DELETE / MOVED_FROM for a single file path.
     * Deletes ONLY that single item from Room with zero full rescan.
     */
    suspend fun deleteSingleFileByPath(path: String) = withContext(Dispatchers.IO) {
        cachedFileDao.deleteById(path)
    }

    /**
     * Called by ContentObserver on MediaStore change for a specific item URI.
     * Queries ONLY that URI and either upserts or deletes that single entry.
     */
    suspend fun syncSingleMediaUri(uri: Uri) = withContext(Dispatchers.IO) {
        val uriStr = uri.toString()
        val category = when {
            uriStr.contains("/images/") -> FileCategory.IMAGES
            uriStr.contains("/video/") -> FileCategory.VIDEOS
            uriStr.contains("/audio/") -> FileCategory.AUDIO
            else -> return@withContext
        }

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )

        var foundEntity: CachedFileEntity? = null
        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)) ?: return@use
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val dataPath = if (dataIdx >= 0) cursor.getString(dataIdx) ?: "" else ""
                    val mime = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE))
                        ?: FileUtils.inferMimeType(name)
                    val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                    val modSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED))

                    if (size > 0L || (dataPath.isNotBlank() && File(dataPath).exists())) {
                        val canonicalId = dataPath.ifBlank { uriStr }
                        val existing = cachedFileDao.getById(canonicalId)
                        foundEntity = buildMediaStoreEntity(
                            id = canonicalId,
                            name = name,
                            dataPath = dataPath,
                            contentUriStr = uriStr,
                            mimeType = mime,
                            sizeBytes = if (size > 0L) size else File(dataPath).length(),
                            lastModified = if (modSec > 0L) modSec * 1000L else System.currentTimeMillis(),
                            category = category,
                            isStarred = existing?.isStarred ?: false
                        )
                    }
                }
            }
        }

        if (foundEntity != null) {
            cachedFileDao.upsert(foundEntity!!)
        } else {
            // Item no longer exists in MediaStore -> remove just this item!
            cachedFileDao.deleteByMediaUri(uriStr)
        }
    }

    suspend fun toggleStarred(file: ManagedFile) = withContext(Dispatchers.IO) {
        cachedFileDao.setStarred(file.id, !file.isStarred)
    }

    suspend fun moveToSafeFolder(file: ManagedFile): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val destFile = uniqueTargetFile(safeVaultDir, file.name)
            openInputStream(file)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Cannot read source file")

            deletePhysicalFile(file)
            cachedFileDao.deleteById(file.id)

            val newEntity = CachedFileEntity(
                id = destFile.absolutePath,
                name = destFile.name,
                extension = FileUtils.getExtension(destFile.name),
                mimeType = file.mimeType,
                sizeBytes = destFile.length(),
                lastModified = destFile.lastModified(),
                uriString = Uri.fromFile(destFile).toString(),
                mediaContentUri = "",
                parentFolder = "Safe folder",
                relativePath = "Safe folder/${destFile.name}",
                categoryName = file.category.name,
                originName = FileOrigin.SAFE_FOLDER.name,
                isInDownloads = false,
                isStarred = file.isStarred,
                isInSafeFolder = true,
                sourceTag = "Safe Folder"
            )
            cachedFileDao.upsert(newEntity)
            newEntity.toDomain()
        }
    }

    suspend fun removeFromSafeFolder(file: ManagedFile): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val targetSubfolder = when (file.category) {
                FileCategory.IMAGES -> "Pictures"
                FileCategory.VIDEOS -> "Movies"
                FileCategory.AUDIO -> "Music"
                FileCategory.DOWNLOADS -> "Download"
                FileCategory.ARCHIVES -> "VioletFiles/Converted"
                FileCategory.DOCUMENTS -> "Documents"
            }
            val baseRoot = getPrimaryStorageRoot()
            val destDir = File(baseRoot, targetSubfolder).apply { mkdirs() }
            val destFile = uniqueTargetFile(destDir, file.name)

            openInputStream(file)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Cannot read safe file")

            deletePhysicalFile(file)
            cachedFileDao.deleteById(file.id)

            val newEntity = buildEntityFromFile(
                file = destFile,
                root = baseRoot,
                origin = if (StoragePermissions.hasAllFilesAccess(context)) FileOrigin.EXTERNAL_STORAGE else FileOrigin.APP_VAULT,
                isSafe = false,
                isStarred = file.isStarred,
                existingMediaUri = ""
            )
            cachedFileDao.upsert(newEntity)
            newEntity.toDomain()
        }
    }

    suspend fun renameFile(file: ManagedFile, newNameRaw: String): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val sanitized = newNameRaw.trim().replace("/", "_")
            require(sanitized.isNotBlank()) { "Filename cannot be empty" }
            val finalName = if (FileUtils.getExtension(sanitized).isEmpty() && file.extension.isNotEmpty()) {
                "$sanitized.${file.extension}"
            } else {
                sanitized
            }

            val oldPath = if (!file.id.startsWith("content://")) file.id else file.uriString.removePrefix("file://")
            val oldFile = File(oldPath)
            require(oldFile.exists()) { "Source file no longer exists on disk" }
            val target = File(oldFile.parentFile, finalName)
            require(!target.exists()) { "A file named '$finalName' already exists" }
            require(oldFile.renameTo(target)) { "Failed to rename file" }

            cachedFileDao.deleteById(file.id)
            val updated = buildEntityFromFile(
                file = target,
                root = getPrimaryStorageRoot(),
                origin = file.origin,
                isSafe = file.isInSafeFolder,
                isStarred = file.isStarred,
                existingMediaUri = ""
            )
            cachedFileDao.upsert(updated)
            updated.toDomain()
        }
    }

    suspend fun createQuickTextDocument(
        fileName: String,
        content: String,
        folderName: String = "Documents"
    ): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val root = getPrimaryStorageRoot()
            val destDir = File(root, folderName).apply { mkdirs() }
            val destFile = uniqueTargetFile(destDir, fileName)
            destFile.writeText(content)
            val entity = buildEntityFromFile(
                file = destFile,
                root = root,
                origin = if (StoragePermissions.hasAllFilesAccess(context)) FileOrigin.EXTERNAL_STORAGE else FileOrigin.APP_VAULT,
                isSafe = false,
                isStarred = false,
                existingMediaUri = ""
            )
            cachedFileDao.upsert(entity)
            entity.toDomain()
        }
    }

    suspend fun createFolder(parentRelativePath: String, folderName: String): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = folderName.trim().replace("/", "_")
            require(cleanName.isNotBlank()) { "Folder name cannot be empty" }
            val root = getPrimaryStorageRoot()
            val base = if (parentRelativePath.isBlank()) root else File(root, parentRelativePath)
            val newDir = File(base, cleanName)
            require(!newDir.exists()) { "Folder '$cleanName' already exists" }
            require(newDir.mkdirs()) { "Unable to create folder" }
            newDir
        }
    }

    fun listInternalDirectories(relativePath: String): List<FolderItem> {
        val root = getPrimaryStorageRoot()
        val dir = if (relativePath.isBlank()) root else File(root, relativePath)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && !isIgnoredSystemPath(it.absolutePath) }
            ?.map { sub ->
                val rel = runCatching { sub.relativeTo(root).path }.getOrDefault(sub.name)
                val count = sub.listFiles()?.count { !it.name.startsWith(".") } ?: 0
                FolderItem(
                    name = sub.name,
                    relativePath = rel,
                    absolutePath = sub.absolutePath,
                    childCount = count
                )
            }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
    }

    suspend fun registerConvertedFile(
        outputFile: File,
        sourceName: String,
        sourceExt: String,
        targetExt: String,
        notes: String
    ): ManagedFile = withContext(Dispatchers.IO) {
        val root = getPrimaryStorageRoot()
        val entity = buildEntityFromFile(
            file = outputFile,
            root = if (outputFile.absolutePath.startsWith(root.absolutePath)) root else vaultRoot,
            origin = if (StoragePermissions.hasAllFilesAccess(context)) FileOrigin.EXTERNAL_STORAGE else FileOrigin.APP_VAULT,
            isSafe = false,
            isStarred = false,
            existingMediaUri = "",
            overrideSourceTag = "Converted · ${sourceExt.uppercase()}→${targetExt.uppercase()}"
        )
        cachedFileDao.upsert(entity)
        conversionHistoryDao.insertRecord(
            ConversionRecordEntity(
                sourceName = sourceName,
                sourceFormat = sourceExt.uppercase(),
                targetFormat = targetExt.uppercase(),
                outputName = outputFile.name,
                outputUriString = entity.uriString,
                outputSizeBytes = outputFile.length(),
                timestamp = System.currentTimeMillis(),
                notes = notes
            )
        )
        entity.toDomain()
    }

    suspend fun exportToPublicDownloads(file: ManagedFile): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (StoragePermissions.hasAllFilesAccess(context)) {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(downloadsDir, "VioletFiles").apply { mkdirs() }
                val destFile = uniqueTargetFile(targetDir, file.name)
                openInputStream(file)?.use { input ->
                    destFile.outputStream().use { out -> input.copyTo(out) }
                } ?: error("Failed to read source file")
                upsertSingleFileFromPath(destFile)
                "Saved to Download/VioletFiles/${destFile.name}"
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.MIME_TYPE, file.mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/VioletFiles")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("Failed to create entry in Downloads")
                resolver.openOutputStream(destUri)?.use { out ->
                    openInputStream(file)?.use { input -> input.copyTo(out) }
                        ?: error("Failed to read source file")
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(destUri, values, null, null)
                "Saved to Downloads/VioletFiles/${file.name}"
            } else {
                val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(downloads, "VioletFiles").apply { mkdirs() }
                val destFile = uniqueTargetFile(targetDir, file.name)
                openInputStream(file)?.use { input ->
                    destFile.outputStream().use { out -> input.copyTo(out) }
                } ?: error("Failed to read source file")
                "Saved to ${destFile.absolutePath}"
            }
        }
    }

    fun openInputStream(file: ManagedFile): InputStream? {
        return try {
            val diskPath = if (!file.id.startsWith("content://")) File(file.id) else null
            if (diskPath != null && diskPath.exists() && diskPath.canRead()) {
                diskPath.inputStream()
            } else if (file.uriString.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(file.uriString))
            } else {
                File(file.uriString.removePrefix("file://")).inputStream()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun resolveLocalTempCopy(file: ManagedFile): File {
        if (!file.id.startsWith("content://")) {
            val direct = File(file.id)
            if (direct.exists() && direct.canRead()) return direct
        }
        if (!file.uriString.startsWith("content://")) {
            val direct = File(file.uriString.removePrefix("file://"))
            if (direct.exists() && direct.canRead()) return direct
        }
        val cacheDir = File(context.cacheDir, "converter_tmp").apply { mkdirs() }
        val temp = File(cacheDir, file.name)
        openInputStream(file)?.use { input ->
            temp.outputStream().use { out -> input.copyTo(out) }
        } ?: error("Unable to open ${file.name}")
        return temp
    }

    fun uniqueTargetFile(directory: File, desiredName: String): File {
        val base = desiredName.substringBeforeLast('.', desiredName)
        val ext = FileUtils.getExtension(desiredName)
        var candidate = File(directory, desiredName)
        var counter = 1
        while (candidate.exists()) {
            val nextName = if (ext.isNotEmpty()) "${base}_($counter).$ext" else "${base}_($counter)"
            candidate = File(directory, nextName)
            counter++
        }
        return candidate
    }

    // --- MediaStore Scanner (Images, Videos, Audio) ---
    private fun scanMediaStoreCollection(
        collectionUri: Uri,
        category: FileCategory,
        starredIds: Set<String>,
        out: MutableMap<String, CachedFileEntity>
    ) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        runCatching {
            context.contentResolver.query(
                collectionUri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val dataPath = if (dataCol >= 0) cursor.getString(dataCol) ?: "" else ""
                    if (dataPath.isNotBlank() && isIgnoredSystemPath(dataPath)) continue

                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                    if (size <= 0L) continue
                    val modSec = if (modCol >= 0) cursor.getLong(modCol) else 0L
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: FileUtils.inferMimeType(name)
                    else FileUtils.inferMimeType(name)

                    val contentUriStr = ContentUris.withAppendedId(collectionUri, rowId).toString()
                    val canonicalId = dataPath.ifBlank { contentUriStr }
                    val entity = buildMediaStoreEntity(
                        id = canonicalId,
                        name = name,
                        dataPath = dataPath,
                        contentUriStr = contentUriStr,
                        mimeType = mime,
                        sizeBytes = size,
                        lastModified = modSec * 1000L,
                        category = category,
                        isStarred = starredIds.contains(canonicalId)
                    )
                    out[entity.id] = entity
                }
            }
        }
    }

    private fun buildMediaStoreEntity(
        id: String,
        name: String,
        dataPath: String,
        contentUriStr: String,
        mimeType: String,
        sizeBytes: Long,
        lastModified: Long,
        category: FileCategory,
        isStarred: Boolean
    ): CachedFileEntity {
        val ext = FileUtils.getExtension(name)
        val root = Environment.getExternalStorageDirectory().absolutePath
        val fileObj = if (dataPath.isNotBlank()) File(dataPath) else null
        val parent = fileObj?.parentFile?.name ?: category.label
        val rel = if (dataPath.startsWith(root)) dataPath.removePrefix("$root/") else "$parent/$name"
        val inDownloads = dataPath.contains("/Download/", ignoreCase = true)
        val playableUri = if (fileObj != null && fileObj.exists() && fileObj.canRead()) {
            Uri.fromFile(fileObj).toString()
        } else {
            contentUriStr
        }

        return CachedFileEntity(
            id = id,
            name = name,
            extension = ext,
            mimeType = FileUtils.inferMimeType(name, mimeType),
            sizeBytes = sizeBytes,
            lastModified = lastModified,
            uriString = playableUri,
            mediaContentUri = contentUriStr,
            parentFolder = parent,
            relativePath = rel,
            categoryName = category.name,
            originName = FileOrigin.MEDIA_STORE.name,
            isInDownloads = inDownloads,
            isStarred = isStarred,
            isInSafeFolder = false,
            sourceTag = parent
        )
    }

    // --- Direct File API Traversal (Documents, Downloads, ZIPs & External Root) ---
    private fun traverseExternalDirectory(
        dir: File,
        root: File,
        starredIds: Set<String>,
        out: MutableMap<String, CachedFileEntity>,
        depth: Int = 0
    ) {
        if (depth > 8 || !dir.exists() || !dir.isDirectory) return
        if (dir.name.startsWith(".") || isIgnoredSystemPath(dir.absolutePath)) return

        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                traverseExternalDirectory(child, root, starredIds, out, depth + 1)
            } else if (child.isFile && !child.name.startsWith(".")) {
                // Skip if already indexed via MediaStore with the exact same canonical path
                if (out.containsKey(child.absolutePath)) continue

                val ext = FileUtils.getExtension(child.name)
                val mime = FileUtils.inferMimeType(child.name)
                val isMedia = mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")
                val inDownloads = child.absolutePath.contains("/Download/", ignoreCase = true) ||
                    child.parentFile?.name.equals("Download", ignoreCase = true)
                val inDocsOrConverted = child.absolutePath.contains("/Documents/", ignoreCase = true) ||
                    child.absolutePath.contains("/VioletFiles/", ignoreCase = true)
                val isDocOrArchive = ext in DOC_AND_ARCHIVE_EXTS

                // Index Documents, Downloads, ZIPs/Archives, and files in Documents/VioletFiles directly
                if (isDocOrArchive || inDownloads || inDocsOrConverted || !isMedia) {
                    val entity = buildEntityFromFile(
                        file = child,
                        root = root,
                        origin = FileOrigin.EXTERNAL_STORAGE,
                        isSafe = false,
                        isStarred = starredIds.contains(child.absolutePath),
                        existingMediaUri = ""
                    )
                    out[entity.id] = entity
                }
            }
        }
    }

    private fun traverseAppVaultDirectory(
        dir: File,
        root: File,
        origin: FileOrigin,
        isSafe: Boolean,
        starredIds: Set<String>,
        out: MutableMap<String, CachedFileEntity>
    ) {
        if (!dir.exists() || !dir.isDirectory) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                traverseAppVaultDirectory(child, root, origin, isSafe, starredIds, out)
            } else if (child.isFile && !child.name.startsWith(".")) {
                val entity = buildEntityFromFile(
                    file = child,
                    root = root,
                    origin = origin,
                    isSafe = isSafe,
                    isStarred = starredIds.contains(child.absolutePath),
                    existingMediaUri = ""
                )
                out[entity.id] = entity
            }
        }
    }

    private fun buildEntityFromFile(
        file: File,
        root: File,
        origin: FileOrigin,
        isSafe: Boolean,
        isStarred: Boolean,
        existingMediaUri: String,
        overrideSourceTag: String? = null
    ): CachedFileEntity {
        val ext = FileUtils.getExtension(file.name)
        val mime = FileUtils.inferMimeType(file.name)
        val parentName = if (isSafe) "Safe folder" else (file.parentFile?.name ?: "Internal")
        val rel = if (isSafe) {
            "Safe folder/${file.name}"
        } else {
            runCatching { file.relativeTo(root).path }.getOrDefault(file.name)
        }
        val inDownloads = !isSafe && (
            file.absolutePath.contains("/Download/", ignoreCase = true) ||
                parentName.equals("Download", ignoreCase = true) ||
                parentName.equals("Downloads", ignoreCase = true)
            )
        val category = FileUtils.classifyCategory(ext, mime, parentName)

        return CachedFileEntity(
            id = file.absolutePath,
            name = file.name,
            extension = ext,
            mimeType = mime,
            sizeBytes = file.length(),
            lastModified = file.lastModified(),
            uriString = Uri.fromFile(file).toString(),
            mediaContentUri = existingMediaUri,
            parentFolder = parentName,
            relativePath = rel,
            categoryName = category.name,
            originName = origin.name,
            isInDownloads = inDownloads,
            isStarred = isStarred,
            isInSafeFolder = isSafe,
            sourceTag = overrideSourceTag ?: parentName
        )
    }

    private fun isIgnoredSystemPath(path: String): Boolean {
        val lower = path.lowercase()
        return lower.contains("/android/data") ||
            lower.contains("/android/obb") ||
            lower.contains("/android/media") ||
            lower.contains("/.thumbnails") ||
            lower.contains("/.trash")
    }

    private fun CachedFileEntity.toDomain(): ManagedFile = ManagedFile(
        id = id,
        name = name,
        extension = extension,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        lastModified = lastModified,
        uriString = uriString,
        mediaContentUri = mediaContentUri,
        parentFolder = parentFolder,
        relativePath = relativePath,
        category = runCatching { FileCategory.valueOf(categoryName) }.getOrDefault(FileCategory.DOCUMENTS),
        origin = runCatching { FileOrigin.valueOf(originName) }.getOrDefault(FileOrigin.EXTERNAL_STORAGE),
        isInDownloads = isInDownloads,
        isStarred = isStarred,
        isInSafeFolder = isInSafeFolder,
        sourceTag = sourceTag
    )

    companion object {
        private val DOC_AND_ARCHIVE_EXTS = setOf(
            "pdf", "doc", "docx", "txt", "md", "markdown", "html", "htm",
            "csv", "tsv", "json", "xml", "rtf", "xlsx", "xls", "pptx", "ppt", "log",
            "zip", "rar", "7z", "tar", "gz", "apk"
        )
    }
}
