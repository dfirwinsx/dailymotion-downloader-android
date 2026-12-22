package com.dailymotiondownloader.android.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class PublishedFile(
    val uri: Uri,
    val displayName: String,
    val size: Long,
    val location: String,
    val mimeType: String,
)

/**
 * Copies a finished download from the app's private work folder into a place the user can keep:
 * either the selected Storage Access Framework folder or the shared Movies/Dailymotion collection.
 */
class OutputPublisher(private val context: Context) {
    private val resolver = context.contentResolver

    suspend fun publish(
        sourceFile: File,
        fileName: String,
        mimeType: String,
        treeUri: String?,
        folderName: String,
        onProgress: ((copied: Long, total: Long) -> Unit)? = null,
    ): PublishedFile = withContext(Dispatchers.IO) {
        if (treeUri != null) {
            publishToTree(sourceFile, fileName, mimeType, treeUri, folderName, onProgress)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishToMediaStore(sourceFile, fileName, mimeType, folderName, onProgress)
        } else {
            publishToPublicDirectory(sourceFile, fileName, mimeType, folderName, onProgress)
        }
    }

    /** Where a download will be saved, for display before it starts. */
    fun defaultLocationLabel(): String = defaultRelativePath("video/mp4").trimEnd('/')

    /**
     * Picks the name of the new folder for a download run: [baseName], or "name (2)", "name (3)" …
     * when a folder with that name already exists in the destination. Never throws; the publish
     * step reports storage problems with a proper message.
     */
    fun uniqueFolderName(baseName: String, treeUri: String?): String {
        val base = DownloadFolders.sanitize(baseName)
        return try {
            DownloadFolders.unique(base) { folderExists(it, treeUri) }
        } catch (_: Exception) {
            base
        }
    }

    private fun folderExists(folderName: String, treeUri: String?): Boolean {
        if (treeUri != null) {
            val tree = DocumentFile.fromTreeUri(context, Uri.parse(treeUri)) ?: return false
            return tree.findFile(folderName) != null
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaStoreFolderExists(folderName)
        } else {
            @Suppress("DEPRECATION")
            publicFolderExists(folderName)
        }
    }

    // ------------------------------------------------------------------ SAF folder

    private suspend fun publishToTree(
        sourceFile: File,
        fileName: String,
        mimeType: String,
        treeUri: String,
        folderName: String,
        onProgress: ((Long, Long) -> Unit)?,
    ): PublishedFile {
        val tree = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: throw IOException("The selected save folder is no longer available. Choose it again.")
        if (!tree.exists() || !tree.canWrite()) {
            throw IOException("The app cannot write to the selected save folder. Choose it again.")
        }

        // Setiap unduhan mendapat subfolder baru di dalam folder yang dipilih.
        val folder = tree.createDirectory(folderName)
            ?: tree.findFile(folderName)?.takeIf { it.isDirectory }
            ?: throw IOException("Could not create the folder “$folderName” in the selected save folder.")

        val displayName = uniqueTreeName(folder, fileName)
        val document = folder.createFile(mimeType, displayName)
            ?: throw IOException("Could not create the video inside “$folderName”.")

        try {
            copyInto(sourceFile, onProgress) {
                resolver.openOutputStream(document.uri, "w")
                    ?: throw IOException("Could not open the selected save folder for writing.")
            }

            return PublishedFile(
                uri = document.uri,
                displayName = document.name ?: displayName,
                size = sourceFile.length(),
                location = listOfNotNull(tree.name, folderName).joinToString("/"),
                mimeType = mimeType,
            )
        } catch (e: Throwable) {
            try {
                document.delete()
            } catch (_: Exception) {
                // Best effort.
            }
            throw e
        }
    }

    private fun uniqueTreeName(tree: DocumentFile, fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""

        var candidate = fileName
        var i = 1
        while (tree.findFile(candidate) != null) {
            candidate = "$base ($i)$extension"
            i++
        }
        return candidate
    }

    // ------------------------------------------------------------------ MediaStore (Android 10+)

    private suspend fun publishToMediaStore(
        sourceFile: File,
        fileName: String,
        mimeType: String,
        folderName: String,
        onProgress: ((Long, Long) -> Unit)?,
    ): PublishedFile {
        val relativePath = defaultRelativePath(mimeType) + folderName + "/"
        val collection = if (mimeType == "video/mp2t") {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val displayName = uniqueMediaStoreName(collection, fileName, relativePath)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IOException("Could not create the video in ${relativePath.trimEnd('/')}.")

        try {
            copyInto(sourceFile, onProgress) {
                resolver.openOutputStream(uri)
                    ?: throw IOException("Could not open the shared video folder for writing.")
            }

            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)

            return PublishedFile(
                uri = uri,
                displayName = displayName,
                size = sourceFile.length(),
                location = relativePath.trimEnd('/'),
                mimeType = mimeType,
            )
        } catch (e: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
                // Best effort.
            }
            throw e
        }
    }

    private fun uniqueMediaStoreName(collection: Uri, fileName: String, relativePath: String): String {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""

        var candidate = fileName
        var i = 1

        while (mediaStoreNameExists(collection, candidate, relativePath)) {
            candidate = "$base ($i)$extension"
            i++
        }
        return candidate
    }

    private fun mediaStoreNameExists(collection: Uri, displayName: String, relativePath: String): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(displayName, relativePath)

        return resolver.query(collection, projection, selection, args, null)?.use { cursor ->
            cursor.moveToFirst()
        } ?: false
    }

    /** True when a folder with this name already holds files in Movies/Dailymotion or Download/Dailymotion. */
    private fun mediaStoreFolderExists(folderName: String): Boolean {
        val movies = "${Environment.DIRECTORY_MOVIES}/Dailymotion/$folderName/"
        val downloads = "${Environment.DIRECTORY_DOWNLOADS}/Dailymotion/$folderName/"

        val videoCollection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        if (relativePathExists(videoCollection, movies)) return true

        val downloadsCollection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return relativePathExists(downloadsCollection, downloads)
    }

    private fun relativePathExists(collection: Uri, relativePath: String): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"

        return resolver.query(collection, projection, selection, arrayOf(relativePath), null)?.use { cursor ->
            cursor.moveToFirst()
        } ?: false
    }

    // ------------------------------------------------------------------ public folder (Android 9 and older)

    @Suppress("DEPRECATION")
    private suspend fun publishToPublicDirectory(
        sourceFile: File,
        fileName: String,
        mimeType: String,
        folderName: String,
        onProgress: ((Long, Long) -> Unit)?,
    ): PublishedFile {
        val relativePath = defaultRelativePath(mimeType) + folderName + "/"
        val root = if (mimeType == "video/mp2t") {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } else {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        }
        val directory = File(File(root, "Dailymotion"), folderName)

        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Could not create ${relativePath.trimEnd('/')}.")
        }

        val displayName = uniqueFile(directory, fileName)
        val target = File(directory, displayName)

        try {
            copyInto(sourceFile, onProgress) {
                java.io.FileOutputStream(target)
            }

            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", target)
            return PublishedFile(
                uri = uri,
                displayName = displayName,
                size = target.length(),
                location = relativePath.trimEnd('/'),
                mimeType = mimeType,
            )
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
    }

    private fun uniqueFile(directory: File, fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""

        var candidate = fileName
        var i = 1
        while (File(directory, candidate).exists()) {
            candidate = "$base ($i)$extension"
            i++
        }
        return candidate
    }

    // ------------------------------------------------------------------ helpers

    @Suppress("DEPRECATION")
    private fun publicFolderExists(folderName: String): Boolean {
        val movies = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "Dailymotion/$folderName",
        )
        if (movies.exists()) return true

        val downloads = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Dailymotion/$folderName",
        )
        return downloads.exists()
    }

    private fun defaultRelativePath(mimeType: String): String =
        if (mimeType == "video/mp2t") {
            "Download/Dailymotion/"
        } else {
            "${Environment.DIRECTORY_MOVIES}/Dailymotion/"
        }

    private suspend fun copyInto(
        sourceFile: File,
        onProgress: ((Long, Long) -> Unit)?,
        openOutput: () -> java.io.OutputStream,
    ) {
        val total = sourceFile.length()
        var copied = 0L
        var lastReportNs = 0L

        try {
            java.io.FileInputStream(sourceFile).use { input ->
                openOutput().use { output ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read

                        val now = System.nanoTime()
                        if (onProgress != null && (now - lastReportNs >= 120_000_000L || copied >= total)) {
                            lastReportNs = now
                            onProgress(copied, total)
                        }
                    }
                    output.flush()
                }
            }
        } catch (e: SecurityException) {
            throw IOException("Storage permission is required to save to the shared folder.", e)
        }
        if (copied == 0L && total > 0) {
            throw IOException("Could not copy the video to its destination.")
        }
    }
}
