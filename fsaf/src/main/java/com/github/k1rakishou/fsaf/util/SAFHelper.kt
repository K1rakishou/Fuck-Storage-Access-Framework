package com.github.k1rakishou.fsaf.util

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.document_file.SnapshotDocumentFile
import com.github.k1rakishou.fsaf.extensions.safeCapacity
import com.github.k1rakishou.fsaf.file.Segment
import com.github.k1rakishou.fsaf.manager.base_directory.BaseDirectory
import com.github.k1rakishou.fsaf.manager.base_directory.DirectoryManager
import java.util.*
import kotlin.collections.ArrayList

object SAFHelper {
  private const val TAG = "SAFHelper"
  private const val PATH_TREE = "tree"
  private const val PATH_DOCUMENT = "document"
  private const val SQLITE_IN_OPERATOR_BATCH_SIZE = 950

  /**
   * We want to sort files with the most segments count being at the beginning of the list, i.e:
   * /123
   * /123/456
   * /123/456/567
   * /123/1.txt
   * /123/2.txt
   * /123/3.txt
   * /123/456/1.txt
   * /123/456/2.txt
   * /123/456/3.txt
   * /123/456/567/1.txt
   * /123/456/567/2.txt
   * /123/456/567/3.txt
   * /123/456/567/4.txt
   *
   * Why? Because if the order is reversed, and lets say only the /123 directory exists, then if we
   * attempt to access the innermost file we will likely get an exception because intermediate
   * directories do not exist.
   * */
  private val ITERATED_FILE_COMPARATOR = Comparator<IteratedFile<*>> { iterFile1, iterFile2 ->
    if (iterFile1.isDirectory) {
      return@Comparator -1
    }

    if (iterFile2.isDirectory) {
      return@Comparator 1
    }

    return@Comparator 0
  }

  private val columns = arrayOf(
    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
    DocumentsContract.Document.COLUMN_MIME_TYPE,
    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    DocumentsContract.Document.COLUMN_FLAGS,
    DocumentsContract.Document.COLUMN_SIZE
  )

  /**
   * Authorities of DocumentsProviders whose document ids are built from file paths, e.g.
   * ExternalStorageProvider: "primary:Download/dir/file.txt". For those we can build a child's
   * document id ourselves and query it directly (one IPC call) instead of listing every directory
   * along the path. See [FileManager]'s pathBasedDocumentIdAuthorities parameter.
   * */
  @JvmField
  val PATH_BASED_DOCUMENT_ID_AUTHORITIES: Set<String> = setOf(
    "com.android.externalstorage.documents"
  )

  /**
   * Authorities of DocumentsProviders that replace characters invalid on FAT with '_' when creating
   * a document, e.g. ExternalStorageProvider: "a:b.txt" becomes "a_b.txt". `create()` rejects such
   * names for these providers, see [FileManager]'s fatFileNameAuthorities parameter.
   * */
  @JvmField
  val FAT_FILE_NAME_AUTHORITIES: Set<String> = setOf(
    "com.android.externalstorage.documents"
  )

  /**
   * Characters of [name] that FAT doesn't allow (the same set as Android's
   * FileUtils.isValidFatFilenameChar()).
   * */
  internal fun invalidFatFileNameChars(name: String): List<Char> {
    return name.filter { ch -> ch.code < 0x20 || ch.code == 0x7F || ch in INVALID_FAT_CHARS }
      .toList()
      .distinct()
  }

  private const val INVALID_FAT_CHARS = "\"*/:<>?\\|"

  /**
   * Finds a file that has multiple layers of sub directories
   * */
  fun findDeepFile(
    appContext: Context,
    parentUri: Uri,
    segments: List<Segment>,
    @Suppress("UNUSED_PARAMETER") directoryManager: DirectoryManager
  ): SnapshotDocumentFile? {
    return findDeepFile(appContext, parentUri, segments, PATH_BASED_DOCUMENT_ID_AUTHORITIES)
  }

  /**
   * Finds a file that has multiple layers of sub directories. For providers from
   * [pathBasedDocumentIdAuthorities] this is a single query no matter how deep the file is or how
   * many files the directories contain. For other providers every directory on the path has to be
   * listed.
   * */
  fun findDeepFile(
    appContext: Context,
    parentUri: Uri,
    segments: List<Segment>,
    pathBasedDocumentIdAuthorities: Set<String>
  ): SnapshotDocumentFile? {
    check(segments.isNotEmpty()) { "segments must not be empty" }

    if (parentUri.authority in pathBasedDocumentIdAuthorities && isTreeUri(parentUri)) {
      val names = segments.map { segment -> segment.name }
      if (names.any { name -> !isValidChildName(name) }) {
        return null
      }

      val childDocumentId = buildChildDocumentId(documentIdOf(parentUri), names)
      val childUri = DocumentsContract.buildDocumentUriUsingTree(parentUri, childDocumentId)
      return queryDocument(appContext, childUri)
    }

    var file: SnapshotDocumentFile? = null
    for (segment in segments) {
      val uri = file?.uri() ?: parentUri

      file = findSnapshotFile(appContext, uri, segment.name, false)
        ?: return null
    }

    return file
  }

  /**
   * Loads a document with all of its info (name, mime type, size, etc.) in a single query. Returns
   * null if the document does not exist or cannot be accessed. [uri] may be a tree uri (the
   * document the tree points at is loaded), a document uri inside a tree or a single document uri.
   * */
  fun queryDocument(appContext: Context, uri: Uri): SnapshotDocumentFile? {
    val documentUri = toDocumentUri(uri)

    val cursor = try {
      appContext.contentResolver.query(documentUri, columns, null, null, null)
    } catch (error: Exception) {
      // Providers report a missing document either with a null cursor or by throwing (e.g.
      // ExternalStorageProvider throws IllegalArgumentException, and SecurityException is thrown
      // when the permission was revoked). A missing file is a normal outcome, so only debug level.
      Log.d(TAG, "queryDocument() query failed, uri = $documentUri, error = ${error.message}")
      null
    }

    return cursor?.use {
      if (!it.moveToFirst()) {
        return@use null
      }

      return@use snapshotFromCursor(appContext, documentUri, it)
    }
  }

  /**
   * [isTreeUri] is not used anymore, it's kept for compatibility (whether the parent is the root of
   * the tree is now detected from the uri itself).
   * */
  fun findCachingFile(
    appContext: Context,
    parentUri: Uri,
    name: String,
    isTreeUri: Boolean
  ): CachingDocumentFile? {
    return findSnapshotFile(appContext, parentUri, name, isTreeUri)
  }

  /**
   * [isTreeUri] is not used anymore, it's kept for compatibility (whether the parent is the root of
   * the tree is now detected from the uri itself).
   * */
  fun findSnapshotFile(
    appContext: Context,
    parentUri: Uri,
    name: String,
    isTreeUri: Boolean
  ): SnapshotDocumentFile? {
    return findFile(appContext, parentUri, name, isTreeUri) { documentFile, preloadedInfo ->
      return@findFile SnapshotDocumentFile(
        appContext,
        documentFile,
        preloadedInfo.displayName,
        preloadedInfo.mimeType,
        preloadedInfo.flags,
        preloadedInfo.lastModified,
        preloadedInfo.size
      )
    }
  }

  /**
   * Finds a file by listing the [parentUri] directory and preloads all of it's info (like name
   * size mime type etc.) because every one of those operations require and IPC call which slow as
   * fuck. So it's way faster to just preload all that shit at once.
   *
   * There is no way to ask a DocumentsProvider for a single child by name (child queries ignore
   * the selection), so this has to go through the whole directory listing.
   *
   * An exact name match is preferred. If there is none, a case-insensitive match is returned
   * (some storages are case-insensitive).
   *
   * [isTreeUri] is not used anymore, it's kept for compatibility.
   * */
  fun <T> findFile(
    appContext: Context,
    parentUri: Uri,
    name: String,
    @Suppress("UNUSED_PARAMETER") isTreeUri: Boolean,
    mapper: (DocumentFile, PreloadedInfo) -> T
  ): T? {
    val childrenUri = childrenUri(parentUri)
    val contentResolver = appContext.contentResolver

    return contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
      var caseInsensitiveMatch: T? = null

      while (cursor.moveToNext()) {
        val displayName = cursor.getString(2)
          ?: continue

        val isExactMatch = displayName == name
        if (!isExactMatch && (caseInsensitiveMatch != null || !displayName.equals(name, ignoreCase = true))) {
          continue
        }

        val documentId = cursor.getString(0)
        val mimeType = cursor.getString(1)
        val lastModified = cursor.getLong(3)
        val flags = cursor.getInt(4)
        val size = cursor.getLong(5)

        val fileUri = DocumentsContract.buildDocumentUriUsingTree(
          parentUri,
          documentId
        )

        val documentFile = DocumentFile.fromSingleUri(
          appContext,
          fileUri
        ) ?: continue

        val mapped = mapper(
          documentFile,
          PreloadedInfo(
            documentId,
            mimeType,
            displayName,
            lastModified,
            flags,
            size
          )
        )

        if (isExactMatch) {
          return@use mapped
        }

        caseInsensitiveMatch = mapped
      }

      return@use caseInsensitiveMatch
    }
  }

  fun <T> findManyFilesInDir(
    appContext: Context,
    dirUri: Uri,
    nameList: List<String>,
    mapper: (DocumentFile, PreloadedInfo) -> T
  ): List<T> {
    if (nameList.isEmpty()) {
      return emptyList()
    }

    val nameListBatched = nameList.chunked(SQLITE_IN_OPERATOR_BATCH_SIZE)
    val resultList = ArrayList<IteratedFile<T>>(safeCapacity(nameList))

    for (batch in nameListBatched) {
      val selection = DocumentsContract.Document.COLUMN_DISPLAY_NAME +
        " IN (" + batch.joinToString(separator = "?,") + ")"

      // FIXME: won't work if dirUri is not the treeDirectory (the root, or the base directory)
      //  but a nested directory
      val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
        dirUri,
        DocumentsContract.getTreeDocumentId(dirUri)
      )

      val contentResolver = appContext.contentResolver
      val lowerCaseNameSet = batch
        .map { name -> name.lowercase() }
        .toSet()

      resultList += contentResolver.query(
        childrenUri,
        columns,
        selection,
        batch.toTypedArray(),
        null
      )
        ?.use { cursor -> iterateCursor(appContext, dirUri, cursor, lowerCaseNameSet, mapper) }
        ?: emptyList()
    }

    return resultList.sortedWith(ITERATED_FILE_COMPARATOR)
      .map { iteratedFile -> iteratedFile.file }
  }

  private fun <T> iterateCursor(
    appContext: Context,
    dirUri: Uri,
    cursor: Cursor,
    lowerCaseNameSet: Set<String>,
    mapper: (DocumentFile, PreloadedInfo) -> T
  ): MutableList<IteratedFile<T>> {
    val resultList = mutableListOf<IteratedFile<T>>()

    while (cursor.moveToNext()) {
      val displayName = cursor.getString(2)
      if (displayName.lowercase() !in lowerCaseNameSet) {
        continue
      }

      val documentId = cursor.getString(0)
      val mimeType = cursor.getString(1)
      val lastModified = cursor.getLong(3)
      val flags = cursor.getInt(4)
      val size = cursor.getLong(5)

      val fileUri = DocumentsContract.buildDocumentUriUsingTree(
        dirUri,
        documentId
      )

      val documentFile = DocumentFile.fromSingleUri(
        appContext,
        fileUri
      )

      if (documentFile == null) {
        continue
      }

      val mapped = mapper(
        documentFile,
        PreloadedInfo(
          documentId,
          mimeType,
          displayName,
          lastModified,
          flags,
          size
        )
      )

      if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
        resultList.add(0, IteratedFile(mapped, true))
      } else {
        resultList += IteratedFile(mapped, false)
      }
    }
    return resultList
  }

  /**
   * Same as above but preloads the whole directory. Directories come first.
   *
   * [isTreeUri] is not used anymore, it's kept for compatibility.
   * */
  fun listFilesFast(
    appContext: Context,
    parentUri: Uri,
    @Suppress("UNUSED_PARAMETER") isTreeUri: Boolean
  ): List<SnapshotDocumentFile> {
    val resolver = appContext.contentResolver
    val childrenUri = childrenUri(parentUri)

    return resolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
      val directories = mutableListOf<SnapshotDocumentFile>()
      val files = mutableListOf<SnapshotDocumentFile>()

      while (cursor.moveToNext()) {
        val documentId = cursor.getString(0)

        val documentUri = DocumentsContract.buildDocumentUriUsingTree(
          parentUri,
          documentId
        )

        check(parentUri != documentUri) {
          "Result documentUri is the same as the parentUri, docUri = $documentUri"
        }

        val snapshotDocumentFile = snapshotFromCursor(appContext, documentUri, cursor)
        if (snapshotDocumentFile == null) {
          Log.e(TAG, "listFilesFast() documentFile == null, documentUri = $documentUri")
          continue
        }

        if (snapshotDocumentFile.isDirectory()) {
          directories += snapshotDocumentFile
        } else {
          files += snapshotDocumentFile
        }
      }

      return@use directories + files
    } ?: emptyList()
  }

  /**
   * Creates a [SnapshotDocumentFile] out of the current row of a cursor that was queried with
   * [columns].
   * */
  private fun snapshotFromCursor(
    appContext: Context,
    documentUri: Uri,
    cursor: Cursor
  ): SnapshotDocumentFile? {
    val mimeType = cursor.getString(1)
    val displayName = cursor.getString(2)
    val lastModified = cursor.getLong(3)
    val flags = cursor.getInt(4)
    val size = cursor.getLong(5)

    val documentFile = if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR && isTreeUri(documentUri)) {
      DocumentFile.fromTreeUri(appContext, documentUri)
    } else {
      DocumentFile.fromSingleUri(appContext, documentUri)
    } ?: return null

    return SnapshotDocumentFile(
      appContext,
      documentFile,
      displayName,
      mimeType,
      flags,
      lastModified,
      size
    )
  }

  /**
   * Uri to list the children of [parentUri]. [parentUri] may be either the tree uri itself
   * (content://authority/tree/X) or a document inside the tree
   * (content://authority/tree/X/document/Y).
   * */
  private fun childrenUri(parentUri: Uri): Uri {
    return DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, documentIdOf(parentUri))
  }

  /**
   * Document id of the document [uri] points at. Unlike [DocumentsContract.getDocumentId] it also
   * works for tree uris (returns the id of the tree's root document then).
   * */
  internal fun documentIdOf(uri: Uri): String {
    return if (hasDocumentPart(uri)) {
      DocumentsContract.getDocumentId(uri)
    } else {
      DocumentsContract.getTreeDocumentId(uri)
    }
  }

  /** Converts a tree uri into the uri of the tree's root document, leaves other uris as they are */
  private fun toDocumentUri(uri: Uri): Uri {
    if (!isTreeUri(uri) || hasDocumentPart(uri)) {
      return uri
    }

    return DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
  }

  /** content://authority/tree/X/document/Y or content://authority/document/Y */
  private fun hasDocumentPart(uri: Uri): Boolean {
    val paths = uri.pathSegments
    return (paths.size >= 4 && paths[0] == PATH_TREE && paths[2] == PATH_DOCUMENT) ||
      (paths.size >= 2 && paths[0] == PATH_DOCUMENT)
  }

  /**
   * "primary:" + [a, b] -> "primary:a/b"
   * "primary:Download" + [a, b] -> "primary:Download/a/b"
   * */
  internal fun buildChildDocumentId(parentDocumentId: String, names: List<String>): String {
    val separator = if (parentDocumentId.endsWith(':') || parentDocumentId.endsWith('/')) "" else "/"
    return parentDocumentId + separator + names.joinToString(separator = "/")
  }

  /**
   * Names that would make a path-based document id point somewhere other than a direct child.
   * Such files cannot exist anyway.
   * */
  private fun isValidChildName(name: String): Boolean {
    return name.isNotEmpty() && name != "." && name != ".." && !name.contains('/')
  }

  fun isTreeUri(baseDir: BaseDirectory): Boolean {
    val dirUri = baseDir.getDirUri()
      ?: return false

    return isTreeUri(dirUri)
  }

  /**
   * Checks whether a [uri] is a tree uri
   * */
  fun isTreeUri(uri: Uri): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      return DocumentsContract.isTreeUri(uri)
    }

    // HACK because this shit can only be used in Nougat and above
    val paths = uri.pathSegments
    return paths.size >= 2 && PATH_TREE == paths[0]
  }

  private class IteratedFile<T>(val file: T, val isDirectory: Boolean)

  class PreloadedInfo(
    val documentId: String,
    val mimeType: String,
    val displayName: String,
    val lastModified: Long,
    val flags: Int,
    val size: Long
  )

}