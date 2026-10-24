package com.github.k1rakishou.fsaf.util

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.github.k1rakishou.fsaf.FsafException
import com.github.k1rakishou.fsaf.document_file.SnapshotDocumentFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf.file.Segment
import com.github.k1rakishou.fsaf.manager.base_directory.BaseDirectory

/**
 * Low level DocumentsProvider queries. Internal: the public API is [FileManager].
 * */
internal object SAFHelper {
  private const val TAG = "SAFHelper"
  private const val PATH_TREE = "tree"
  private const val PATH_DOCUMENT = "document"

  private val columns = arrayOf(
    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
    DocumentsContract.Document.COLUMN_MIME_TYPE,
    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    DocumentsContract.Document.COLUMN_FLAGS,
    DocumentsContract.Document.COLUMN_SIZE
  )

  /**
   * Characters of [name] that FAT doesn't allow (the same set as Android's
   * FileUtils.isValidFatFilenameChar()).
   * */
  internal fun invalidFatFileNameChars(name: String): List<Char> {
    return name.filter { ch -> isInvalidFatFileNameChar(ch) }
      .toList()
      .distinct()
  }

  private fun isInvalidFatFileNameChar(ch: Char): Boolean {
    return ch.code < 0x20 || ch.code == 0x7F || ch in INVALID_FAT_CHARS
  }

  /**
   * [name] with every character FAT doesn't allow replaced with '_', the same way
   * ExternalStorageProvider does it (Android's FileUtils.buildValidFatFilename()).
   * */
  internal fun replaceInvalidFatFileNameChars(name: String): String {
    if (name.none { ch -> isInvalidFatFileNameChar(ch) }) {
      return name
    }

    return buildString(name.length) {
      for (ch in name) {
        append(if (isInvalidFatFileNameChar(ch)) '_' else ch)
      }
    }
  }

  /** [replaceInvalidFatFileNameChars] for every segment, keeping the segment types */
  internal fun replaceInvalidFatFileNameChars(segments: List<Segment>): List<Segment> {
    return segments.map { segment ->
      val name = replaceInvalidFatFileNameChars(segment.name)
      when {
        name == segment.name -> segment
        segment.isFileName -> FileSegment(name)
        else -> DirectorySegment(name)
      }
    }
  }

  private const val INVALID_FAT_CHARS = "\"*/:<>?\\|"

  /**
   * Finds a file that has multiple layers of sub directories, succeeds with null if it doesn't
   * exist. For providers from [pathBasedDocumentIdAuthorities] this is a single query no matter how
   * deep the file is or how many files the directories contain. For other providers every directory
   * on the path has to be listed.
   * */
  fun findDeepFileOrError(
    appContext: Context,
    parentUri: Uri,
    segments: List<Segment>,
    pathBasedDocumentIdAuthorities: Set<String>
  ): Result<SnapshotDocumentFile?> {
    check(segments.isNotEmpty()) { "segments must not be empty" }

    if (parentUri.authority in pathBasedDocumentIdAuthorities) {
      val names = segments.map { segment -> segment.name }
      if (names.any { name -> !isValidChildName(name) }) {
        return Result.success(null)
      }

      val childDocumentId = buildChildDocumentId(documentIdOf(parentUri), names)
      val childUri = childDocumentUri(parentUri, childDocumentId)
      return queryDocumentOrError(appContext, childUri)
    }

    var file: SnapshotDocumentFile? = null
    for (segment in segments) {
      val uri = file?.uri() ?: parentUri

      file = findChildOrError(appContext, uri, segment.name)
        .getOrElse { error -> return Result.failure(error) }
        ?: return Result.success(null)
    }

    return Result.success(file)
  }

  /**
   * Loads a document with all of its info (name, mime type, size, etc.) in a single query. [uri]
   * may be a tree uri (the document the tree points at is loaded), a document uri inside a tree or
   * a single document uri. Succeeds with null if it doesn't exist, fails for anything else (e.g. no
   * permission).
   * */
  fun queryDocumentOrError(appContext: Context, uri: Uri): Result<SnapshotDocumentFile?> {
    val documentUri = toDocumentUri(uri)

    val cursor = try {
      appContext.contentResolver.query(documentUri, columns, null, null, null)
    } catch (error: Exception) {
      // Providers report a missing document either with a null cursor or by throwing (e.g.
      // ExternalStorageProvider throws IllegalArgumentException)
      val fsafError = error.toFsafException(documentUri.toString())
      return if (fsafError is FsafException.NotFound) Result.success(null) else Result.failure(fsafError)
    }

    val documentFile = cursor?.use {
      if (!it.moveToFirst()) {
        return@use null
      }

      return@use snapshotFromCursor(appContext, documentUri, it)
    }

    return Result.success(documentFile)
  }

  /**
   * Finds the child [name] of [parentUri] by listing the directory and loads all of its info at once.
   * There is no way to ask a DocumentsProvider for a single child by name (child queries ignore the
   * selection), so this has to go through the whole directory listing.
   *
   * An exact name match is preferred. If there is none, a case-insensitive match is returned
   * (some storages are case-insensitive). Succeeds with null if there is no such child (or no such
   * parent).
   * */
  private fun findChildOrError(appContext: Context, parentUri: Uri, name: String): Result<SnapshotDocumentFile?> {
    val cursor = queryChildren(appContext, parentUri)
      .getOrElse { error ->
        // A missing parent just means the child doesn't exist either
        return if (error is FsafException.NotFound) Result.success(null) else Result.failure(error)
      }

    return Result.success(cursor.use {
      var caseInsensitiveMatch: SnapshotDocumentFile? = null

      while (cursor.moveToNext()) {
        val displayName = cursor.getString(2)
          ?: continue

        val isExactMatch = displayName == name
        if (!isExactMatch && (caseInsensitiveMatch != null || !displayName.equals(name, ignoreCase = true))) {
          continue
        }

        val documentUri = childDocumentUri(parentUri, cursor.getString(0))
        val documentFile = snapshotFromCursor(appContext, documentUri, cursor)
          ?: continue

        if (isExactMatch) {
          return@use documentFile
        }

        caseInsensitiveMatch = documentFile
      }

      return@use caseInsensitiveMatch
    })
  }

  /**
   * All children of [parentUri] with their info, directories first. Fails with [FsafException.NotFound] if [parentUri] doesn't exist (a
   * provider answers the children query of a missing directory with no cursor at all).
   * */
  internal fun listFilesOrError(appContext: Context, parentUri: Uri): Result<List<SnapshotDocumentFile>> {
    val cursor = queryChildren(appContext, parentUri)
      .getOrElse { error -> return Result.failure(error) }

    return Result.success(cursor.use {
      val directories = mutableListOf<SnapshotDocumentFile>()
      val files = mutableListOf<SnapshotDocumentFile>()

      while (cursor.moveToNext()) {
        val documentId = cursor.getString(0)

        val documentUri = childDocumentUri(parentUri, documentId)

        check(parentUri != documentUri) {
          "Result documentUri is the same as the parentUri, docUri = $documentUri"
        }

        val snapshotDocumentFile = snapshotFromCursor(appContext, documentUri, cursor)
        if (snapshotDocumentFile == null) {
          Log.e(TAG, "listFilesOrError() documentFile == null, documentUri = $documentUri")
          continue
        }

        if (snapshotDocumentFile.isDirectory()) {
          directories += snapshotDocumentFile
        } else {
          files += snapshotDocumentFile
        }
      }

      directories + files
    })
  }

  /** The children cursor of [parentUri], [FsafException.NotFound] when the provider returns none */
  private fun queryChildren(appContext: Context, parentUri: Uri): Result<Cursor> {
    return fsafCatching(parentUri.toString()) {
      appContext.contentResolver.query(childrenUri(parentUri), columns, null, null, null)
        ?: throw FsafException.NotFound(parentUri.toString())
    }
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
   * Uri to list the children of [parentUri]. [parentUri] may be the tree uri itself
   * (content://authority/tree/X), a document inside the tree (content://authority/tree/X/document/Y)
   * or a plain document (content://authority/document/Y).
   * */
  private fun childrenUri(parentUri: Uri): Uri {
    if (!isTreeUri(parentUri)) {
      return DocumentsContract.buildChildDocumentsUri(parentUri.authority, documentIdOf(parentUri))
    }

    return DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, documentIdOf(parentUri))
  }

  /**
   * Uri of the document [documentId] inside [parentUri], in the same form as [parentUri] (inside the
   * same tree, or a plain document uri when [parentUri] has no tree).
   * */
  internal fun childDocumentUri(parentUri: Uri, documentId: String): Uri {
    if (!isTreeUri(parentUri)) {
      return DocumentsContract.buildDocumentUri(parentUri.authority, documentId)
    }

    return DocumentsContract.buildDocumentUriUsingTree(parentUri, documentId)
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
   * Same id written the same way: "primary:/a//b/" -> "primary:a/b", "doc0/a" -> "doc0/a". Only
   * the part after the first ':' is touched, as a path.
   * */
  internal fun normalizeDocumentId(documentId: String): String {
    val pathStart = documentId.indexOf(':') + 1
    val path = documentId.substring(pathStart)
      .split('/')
      .filter { segment -> segment.isNotEmpty() }
      .joinToString(separator = "/")

    return documentId.substring(0, pathStart) + path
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
}
