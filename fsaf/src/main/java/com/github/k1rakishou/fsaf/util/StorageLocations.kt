package com.github.k1rakishou.fsaf.util

import android.os.Environment
import java.io.File
import java.io.IOException

/**
 * Where a file is, in ExternalStorageProvider terms: the id of its storage volume ("primary" or an
 * SD card's uuid like "1234-ABCD") plus the path segments inside that volume. Lets raw files be
 * compared with SAF documents of ExternalStorageProvider.
 * */
internal data class StorageLocation(val storageId: String, val segments: List<String>) {

  /** True if this is strictly inside [dir] (not [dir] itself) */
  fun isInside(dir: StorageLocation): Boolean {
    return storageId == dir.storageId &&
      segments.size > dir.segments.size &&
      segments.subList(0, dir.segments.size) == dir.segments
  }
}

internal object StorageLocations {
  const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

  private const val PRIMARY = "primary"
  private const val HOME = "home"

  /**
   * Location of the raw file at [path], or null if it's not on a storage volume that
   * ExternalStorageProvider exposes (e.g. internal storage like `Context.filesDir`). Such files
   * can never be the same as a SAF document.
   * */
  fun ofRawPath(path: String): StorageLocation? {
    // Resolves symlinks like /sdcard -> /storage/emulated/0
    val canonicalPath = canonical(path)

    val primaryRoot = canonical(Environment.getExternalStorageDirectory().absolutePath)
    relativeSegments(canonicalPath, primaryRoot)?.let { segments ->
      return StorageLocation(PRIMARY, segments)
    }

    // Other volumes (SD cards, USB drives) are mounted at /storage/<uuid>, and <uuid> is also their
    // id in ExternalStorageProvider
    val segments = splitPath(canonicalPath)
    if (segments.size >= 2 && segments[0] == "storage" && segments[1] != "emulated" && segments[1] != "self") {
      return StorageLocation(segments[1], segments.drop(2))
    }

    return null
  }

  /**
   * Location of an ExternalStorageProvider document, or null if [documentId] isn't one of its ids
   * ("<storage id>:<path>").
   * */
  fun ofExternalStorageDocument(documentId: String): StorageLocation? {
    val location = ofPathDocumentId(documentId)
      ?: return null

    // The "Documents" root of ExternalStorageProvider is the Documents folder of primary storage
    if (location.storageId == HOME) {
      return StorageLocation(PRIMARY, listOf(Environment.DIRECTORY_DOCUMENTS) + location.segments)
    }

    return location
  }

  /**
   * Location from any path-based document id ("<storage id>:<path>", see
   * SAFHelper.PATH_BASED_DOCUMENT_ID_AUTHORITIES), or null if [documentId] doesn't look like one.
   * */
  fun ofPathDocumentId(documentId: String): StorageLocation? {
    val colonIndex = documentId.indexOf(':')
    if (colonIndex <= 0) {
      return null
    }

    return StorageLocation(documentId.substring(0, colonIndex), splitPath(documentId.substring(colonIndex + 1)))
  }

  private fun relativeSegments(path: String, root: String): List<String>? {
    val pathSegments = splitPath(path)
    val rootSegments = splitPath(root)

    if (pathSegments.size < rootSegments.size || pathSegments.subList(0, rootSegments.size) != rootSegments) {
      return null
    }

    return pathSegments.drop(rootSegments.size)
  }

  private fun splitPath(path: String): List<String> = path.split('/').filter { segment -> segment.isNotEmpty() }

  private fun canonical(path: String): String {
    return try {
      File(path).canonicalPath
    } catch (error: IOException) {
      File(path).absolutePath
    }
  }
}
