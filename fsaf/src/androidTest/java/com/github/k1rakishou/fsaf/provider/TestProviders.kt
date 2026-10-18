package com.github.k1rakishou.fsaf.provider

import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Document ids are "root:relative/path", exactly like ExternalStorageProvider ("primary:a/b").
 * This is what almost every real FSAF user deals with.
 * */
class PathIdDocumentsProvider : FileBackedDocumentsProvider() {
  override val stats: Stats = Stats()

  override fun docIdFor(file: File): String {
    val relative = file.relativeTo(rootDir).path
    return ROOT_PREFIX + relative
  }

  /**
   * Like ExternalStorageProvider (FileUtils.buildValidFatFilename()): characters that are invalid
   * on FAT are replaced with '_' (B27, verified on a real device)
   * */
  override fun nameForCreate(displayName: String): String {
    return displayName.map { ch ->
      if (ch.code < 0x20 || ch.code == 0x7F || ch in "\"*/:<>?\\|") '_' else ch
    }.joinToString(separator = "")
  }

  override fun fileFor(docId: String): File {
    if (!docId.startsWith(ROOT_PREFIX)) {
      throw FileNotFoundException("Bad document id $docId")
    }

    val relative = docId.removePrefix(ROOT_PREFIX)
    return if (relative.isEmpty()) rootDir else File(rootDir, relative)
  }

  companion object {
    const val AUTHORITY = "com.github.k1rakishou.fsaf.test.pathdocs"
    const val ROOT_DOC_ID = "root:"
    private const val ROOT_PREFIX = "root:"
  }
}

/**
 * Document ids are opaque numbers with no relation to the path, like the Downloads provider
 * ("msf:123") or cloud providers. FSAF cannot build child ids itself here and must list
 * directories.
 * */
class OpaqueIdDocumentsProvider : FileBackedDocumentsProvider() {
  override val stats: Stats = Stats()

  private val idToPath = ConcurrentHashMap<String, String>()
  private val pathToId = ConcurrentHashMap<String, String>()
  private val nextId = AtomicLong(1)

  override fun docIdFor(file: File): String {
    val relative = file.relativeTo(rootDir).path
    if (relative.isEmpty()) {
      return ROOT_DOC_ID
    }

    return pathToId.computeIfAbsent(relative) { path ->
      val id = "doc" + nextId.getAndIncrement()
      idToPath[id] = path
      id
    }
  }

  override fun fileFor(docId: String): File {
    if (docId == ROOT_DOC_ID) {
      return rootDir
    }

    val relative = idToPath[docId]
      ?: throw FileNotFoundException("Unknown document id $docId")

    return File(rootDir, relative)
  }

  override fun onReset() {
    idToPath.clear()
    pathToId.clear()
  }

  companion object {
    const val AUTHORITY = "com.github.k1rakishou.fsaf.test.opaquedocs"
    const val ROOT_DOC_ID = "doc0"
  }
}
