package com.github.k1rakishou.fsaf.manager

import android.content.Context
import android.util.Log
import com.github.k1rakishou.fsaf.BadPathSymbolResolutionStrategy
import com.github.k1rakishou.fsaf.FastFileSearchTree
import com.github.k1rakishou.fsaf.FastFileSearchTreeNode
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.extensions.splitIntoSegments
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.ExternalFile
import com.github.k1rakishou.fsaf.file.Root
import com.github.k1rakishou.fsaf.file.Segment
import com.github.k1rakishou.fsaf.manager.base_directory.DirectoryManager
import com.github.k1rakishou.fsaf.util.SAFHelper
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque

/**
 * A point-in-time view of a SAF directory tree, see [FileManager.createSnapshot]. The whole tree is
 * listed once when the snapshot is created (one query per directory), after that lookups don't
 * touch the provider at all. Use it for bulk work over many files, plain [FileManager] calls are
 * faster for scattered access.
 *
 * Files are identified by their names relative to the snapshot root, so a file can be passed in
 * either as root + segments (e.g. `snapshotRoot.clone(DirectorySegment("a"), FileSegment("b.txt"))`)
 * or as any file returned by this snapshot (listFiles, findFile, create, flattenSegments) plus
 * optional segments. Files that are not inside the snapshot are treated as non-existent.
 *
 * Values (length, last modified, ...) are the ones from the time the snapshot was created, except
 * for files created through the snapshot. Changes made outside of the snapshot are not visible.
 *
 * Thread-safe: every operation holds this snapshot's lock (not a global one).
 * */
class SnapshotFileManager(
  appContext: Context,
  badPathSymbolResolutionStrategy: BadPathSymbolResolutionStrategy,
  directoryManager: DirectoryManager,
  private val snapshotRoot: CachingDocumentFile,
  includeSubDirs: Boolean,
  pathBasedDocumentIdAuthorities: Set<String> = SAFHelper.PATH_BASED_DOCUMENT_ID_AUTHORITIES
) : ExternalFileManager(
  appContext,
  badPathSymbolResolutionStrategy,
  directoryManager,
  pathBasedDocumentIdAuthorities
) {
  /** Keyed by names relative to [snapshotRoot] */
  private val fastFileSearchTree = FastFileSearchTree<CachingDocumentFile>()

  /** Document uri -> its key in [fastFileSearchTree], to resolve files returned by the snapshot */
  private val uriToKey = HashMap<String, List<String>>()

  init {
    val queue = ArrayDeque<Pair<CachingDocumentFile, List<String>>>()
    queue.add(snapshotRoot to emptyList())

    while (queue.isNotEmpty()) {
      val (directory, directoryKey) = queue.poll()!!

      for (child in SAFHelper.listFilesFast(appContext, directory.uri(), false)) {
        val name = child.name()
          ?: continue

        val childKey = directoryKey + name
        insert(childKey, child)

        if (includeSubDirs && child.isDirectory()) {
          queue.add(child to childKey)
        }
      }
    }
  }

  @Synchronized
  override fun create(baseDir: AbstractFile): AbstractFile? {
    return create(baseDir, baseDir.getFileSegments())
  }

  @Synchronized
  override fun create(baseDir: AbstractFile, segments: List<Segment>): ExternalFile? {
    val createdFile = super.create(baseDir, segments)
      ?: return null

    // Same semantics as ExternalFileManager.create(): segments are appended to baseDir's root
    val rootKey = keyOfRoot(baseDir)
      ?: return createdFile

    // Intermediate directories may have been created too, make sure they are all known
    for (depth in 1 until segments.size) {
      val prefixKey = rootKey + segments.take(depth).map { segment -> segment.name }
      if (fastFileSearchTree.findSegment(prefixKey) == null) {
        val intermediate = super.flattenSegments(baseDir.cloneWithRootOnly(segments.take(depth)))
          ?: continue

        insert(prefixKey, intermediate.getFileRoot<CachingDocumentFile>().holder)
      }
    }

    insert(rootKey + segments.map { segment -> segment.name }, createdFile.getFileRoot<CachingDocumentFile>().holder)
    return createdFile
  }

  @Synchronized
  override fun exists(file: AbstractFile): Boolean = find(file)?.exists() ?: false

  @Synchronized
  override fun isFile(file: AbstractFile): Boolean = find(file)?.isFile() ?: false

  @Synchronized
  override fun isDirectory(file: AbstractFile): Boolean = find(file)?.isDirectory() ?: false

  @Synchronized
  override fun canRead(file: AbstractFile): Boolean = find(file)?.canRead() ?: false

  @Synchronized
  override fun canWrite(file: AbstractFile): Boolean = find(file)?.canWrite() ?: false

  override fun getSegmentNames(file: AbstractFile): List<String> {
    return file.getFullPath().splitIntoSegments()
  }

  @Synchronized
  override fun delete(file: AbstractFile): Boolean {
    val key = keyOf(file)
      // Not in the snapshot, so it's already gone (same as the other managers)
      ?: return true

    if (key.isEmpty()) {
      // The snapshot root itself
      return snapshotRoot.delete()
    }

    val cachedFile = fastFileSearchTree.findSegment(key)
      ?: return true

    if (!cachedFile.delete()) {
      return false
    }

    remove(key)
    return true
  }

  @Synchronized
  override fun deleteContent(dir: AbstractFile): Boolean {
    val key = keyOf(dir)
      ?: return true

    val cachedDir = find(dir)
    if (cachedDir != null && !cachedDir.isDirectory()) {
      Log.e(
        TAG,
        "deleteContent() Only directories are supported (files can't have contents anyway)"
      )
      return false
    }

    var allSuccess = true

    // Only the direct children: deleting a directory deletes everything inside it
    for ((childKey, child) in children(key)) {
      if (!child.delete()) {
        allSuccess = false
        continue
      }

      remove(childKey)
    }

    // This may delete only some files and leave other but at least you will know that something
    // went wrong (just don't forget to check the result)
    return allSuccess
  }

  @Synchronized
  override fun getInputStream(file: AbstractFile): InputStream? {
    val cachedFile = find(file)
    if (cachedFile == null) {
      Log.e(TAG, "getInputStream() file is not in the snapshot, path = ${file.getFullPath()}")
      return null
    }

    if (!cachedFile.isFile()) {
      Log.e(TAG, "getInputStream() cachedFile is not a file, uri = ${cachedFile.uri()}")
      return null
    }

    if (!cachedFile.canRead()) {
      Log.e(TAG, "getInputStream() cannot read from cachedFile, uri = ${cachedFile.uri()}")
      return null
    }

    val contentResolver = appContext.contentResolver
    return contentResolver.openInputStream(cachedFile.uri())
  }

  @Synchronized
  override fun getOutputStream(file: AbstractFile): OutputStream? {
    val cachedFile = find(file)
    if (cachedFile == null) {
      Log.e(TAG, "getOutputStream() file is not in the snapshot, path = ${file.getFullPath()}")
      return null
    }

    if (!cachedFile.isFile()) {
      Log.e(TAG, "getOutputStream() cachedFile is not a file, uri = ${cachedFile.uri()}")
      return null
    }

    if (!cachedFile.canWrite()) {
      Log.e(TAG, "getOutputStream() cannot write to cachedFile, uri = ${cachedFile.uri()}")
      return null
    }

    val contentResolver = appContext.contentResolver
    // "wt" because plain "w" (the default) doesn't truncate the file on some providers
    return contentResolver.openOutputStream(cachedFile.uri(), "wt")
  }

  @Synchronized
  override fun getName(file: AbstractFile): String? = find(file)?.name()

  @Synchronized
  override fun flattenSegments(file: AbstractFile): AbstractFile? {
    if (file.getFileSegments().isEmpty()) {
      return file
    }

    return find(file)?.let { cachedFile -> toExternalFile(cachedFile) }
  }

  @Synchronized
  override fun findFile(dir: AbstractFile, fileName: String): ExternalFile? {
    val key = keyOf(dir)
      ?: return null

    return fastFileSearchTree.findSegment(key + fileName)
      ?.let { cachedFile -> toExternalFile(cachedFile) }
  }

  @Synchronized
  override fun getLength(file: AbstractFile): Long = find(file)?.length() ?: 0L

  @Synchronized
  override fun listFiles(dir: AbstractFile): List<ExternalFile> {
    val key = keyOf(dir)
      ?: return emptyList()

    return children(key).map { (_, cachedFile) ->
      ExternalFile(
        appContext,
        badPathSymbolResolutionStrategy,
        Root.DirRoot(cachedFile)
      )
    }
  }

  @Synchronized
  override fun lastModified(file: AbstractFile): Long = find(file)?.lastModified() ?: 0L

  /**
   * Key of [file] relative to the snapshot root ([] for the root itself), or null if [file] is not
   * inside the snapshot.
   * */
  private fun keyOf(file: AbstractFile): List<String>? {
    val rootKey = keyOfRoot(file)
      ?: return null

    return rootKey + file.getFileSegments().map { segment -> segment.name }
  }

  private fun keyOfRoot(file: AbstractFile): List<String>? {
    val holderUri = file.getFileRoot<CachingDocumentFile>().holder.uri().toString()
    if (holderUri == snapshotRoot.uri().toString()) {
      return emptyList()
    }

    return uriToKey[holderUri]
  }

  private fun find(file: AbstractFile): CachingDocumentFile? {
    val key = keyOf(file)
      ?: return null

    if (key.isEmpty()) {
      return snapshotRoot
    }

    return fastFileSearchTree.findSegment(key)
  }

  /** Direct children of the directory with [key], with their keys */
  private fun children(key: List<String>): List<Pair<List<String>, CachingDocumentFile>> {
    val result = mutableListOf<Pair<List<String>, CachingDocumentFile>>()

    val collect = { node: FastFileSearchTreeNode<CachingDocumentFile> ->
      val name = node.getNodeName()
      val value = node.getNodeValue()
      if (name != null && value != null) {
        result += (key + name) to value
      }
    }

    if (key.isEmpty()) {
      val rootChildren = fastFileSearchTree.root.getNodeChildren()
      if (rootChildren.isNotEmpty()) {
        rootChildren.values.forEach(collect)
      }
    } else {
      fastFileSearchTree.visitEverySegmentAfterPath(key, false, collect)
    }

    // Directories first, like ExternalFileManager.listFiles()
    return result.sortedBy { (_, cachedFile) -> !cachedFile.isDirectory() }
  }

  private fun insert(key: List<String>, file: CachingDocumentFile) {
    check(fastFileSearchTree.insertSegments(key, file)) {
      "Couldn't insert $key (${file.uri()}) into the snapshot"
    }

    uriToKey[file.uri().toString()] = key
  }

  /** Removes [key] and everything below it */
  private fun remove(key: List<String>) {
    fastFileSearchTree.findSegment(key)?.let { file -> uriToKey.remove(file.uri().toString()) }
    fastFileSearchTree.visitEverySegmentAfterPath(key, true) { node ->
      node.getNodeValue()?.let { file -> uriToKey.remove(file.uri().toString()) }
    }

    fastFileSearchTree.removeSegments(key)
  }

  /** A copy of this file without its segments, with [segments] instead */
  private fun AbstractFile.cloneWithRootOnly(segments: List<Segment>): AbstractFile {
    return ExternalFile(
      appContext,
      badPathSymbolResolutionStrategy,
      getFileRoot<CachingDocumentFile>(),
      segments
    )
  }

  private fun toExternalFile(cachedFile: CachingDocumentFile): ExternalFile {
    val innerRoot: Root<CachingDocumentFile> = if (cachedFile.isFile()) {
      Root.FileRoot(cachedFile, cachedFile.name() ?: "")
    } else {
      Root.DirRoot(cachedFile)
    }

    return ExternalFile(
      appContext,
      badPathSymbolResolutionStrategy,
      innerRoot
    )
  }

  companion object {
    private const val TAG = "SnapshotFileManager"
  }
}
