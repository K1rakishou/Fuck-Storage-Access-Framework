package com.github.k1rakishou.fsaf.manager

import android.content.Context
import android.provider.DocumentsContract
import com.github.k1rakishou.fsaf.BadPathSymbolResolutionStrategy
import com.github.k1rakishou.fsaf.FsafException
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
import com.github.k1rakishou.fsaf.util.fsafCatching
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
 *
 * Created with [com.github.k1rakishou.fsaf.FileManager.createSnapshotOrError]. The constructor
 * lists the directories and throws an [FsafException] if that fails.
 * */
class SnapshotFileManager internal constructor(
  appContext: Context,
  directoryManager: DirectoryManager,
  private val snapshotRoot: CachingDocumentFile,
  includeSubDirs: Boolean,
  badPathSymbolResolutionStrategy: BadPathSymbolResolutionStrategy,
  pathBasedDocumentIdAuthorities: Set<String>,
  fatFileNameAuthorities: Set<String>
) : ExternalFileManager(
  appContext,
  badPathSymbolResolutionStrategy,
  directoryManager,
  pathBasedDocumentIdAuthorities,
  fatFileNameAuthorities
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

      val children = SAFHelper.listFilesOrError(appContext, directory.uri()).getOrThrow()

      for (child in children) {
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
  override fun createOrError(baseDir: AbstractFile): Result<ExternalFile> {
    return createOrError(baseDir, emptyList())
  }

  @Synchronized
  override fun createOrError(baseDir: AbstractFile, segments: List<Segment>): Result<ExternalFile> {
    val createdFile = super.createOrError(baseDir, segments)
      .getOrElse { error -> return Result.failure(error) }

    // Same semantics as ExternalFileManager.createOrError(): baseDir's own segments + segments,
    // relative to baseDir's root
    val rootKey = keyOfRoot(baseDir)
      ?: return Result.success(createdFile)

    @Suppress("NAME_SHADOWING")
    val segments = providerSegments(baseDir.getFileRoot<CachingDocumentFile>().holder, baseDir.getFileSegments() + segments)
    if (segments.isEmpty()) {
      return Result.success(createdFile)
    }

    // Intermediate directories may have been created too, make sure they are all known
    for (depth in 1 until segments.size) {
      val prefixKey = rootKey + segments.take(depth).map { segment -> segment.name }
      if (fastFileSearchTree.findSegment(prefixKey) == null) {
        val intermediate = super.flattenSegmentsOrError(baseDir.cloneWithRootOnly(segments.take(depth))).getOrNull()
          ?: continue

        insert(prefixKey, intermediate.getFileRoot<CachingDocumentFile>().holder)
      }
    }

    insert(rootKey + segments.map { segment -> segment.name }, createdFile.getFileRoot<CachingDocumentFile>().holder)
    return Result.success(createdFile)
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
  override fun deleteOrError(file: AbstractFile): Result<Unit> {
    val key = keyOf(file)
      // Not in the snapshot, so it's already gone (same as the other managers)
      ?: return Result.success(Unit)

    val cachedFile = if (key.isEmpty()) snapshotRoot else fastFileSearchTree.findSegment(key)
    if (cachedFile == null) {
      return Result.success(Unit)
    }

    deleteDocumentOrError(cachedFile)
      .onFailure { error -> return Result.failure(error) }

    if (key.isNotEmpty()) {
      remove(key)
    }

    return Result.success(Unit)
  }

  @Synchronized
  override fun deleteContentOrError(dir: AbstractFile): Result<Unit> {
    val key = keyOf(dir)
      ?: return Result.failure(FsafException.NotFound(dir.getFullPath()))

    val cachedDir = find(dir)
      ?: return Result.failure(FsafException.NotFound(dir.getFullPath()))

    if (!cachedDir.isDirectory()) {
      return Result.failure(FsafException.NotADirectory(cachedDir.uri().toString()))
    }

    // Only the direct children: deleting a directory deletes everything inside it
    for ((childKey, child) in children(key)) {
      deleteDocumentOrError(child)
        .onFailure { error -> return Result.failure(error) }

      remove(childKey)
    }

    return Result.success(Unit)
  }

  @Synchronized
  override fun getInputStreamOrError(file: AbstractFile): Result<InputStream> {
    val cachedFile = cachedFileOrError(file)
      .getOrElse { error -> return Result.failure(error) }

    // No permission check first, opening checks it anyway (see openOrError)
    return openOrError(cachedFile.uri()) {
      appContext.contentResolver.openInputStream(cachedFile.uri())
    }
  }

  @Synchronized
  override fun getOutputStreamOrError(file: AbstractFile): Result<OutputStream> {
    val cachedFile = cachedFileOrError(file)
      .getOrElse { error -> return Result.failure(error) }

    // No permission check first, opening checks it anyway (see openOrError)
    return openOrError(cachedFile.uri()) {
      // "wt" because plain "w" (the default) doesn't truncate the file on some providers
      appContext.contentResolver.openOutputStream(cachedFile.uri(), "wt")
    }
  }

  @Synchronized
  override fun getNameOrError(file: AbstractFile): Result<String> {
    val name = find(file)?.name()
      ?: return Result.failure(FsafException.NotFound(file.getFullPath()))

    return Result.success(name)
  }

  @Synchronized
  override fun flattenSegmentsOrError(file: AbstractFile): Result<AbstractFile?> {
    if (file.getFileSegments().isEmpty()) {
      return Result.success(file)
    }

    return Result.success(find(file)?.let { cachedFile -> toExternalFile(cachedFile) })
  }

  @Synchronized
  override fun findFileOrError(dir: AbstractFile, fileName: String): Result<AbstractFile?> {
    val key = keyOf(dir)
      ?: return Result.success(null)

    return Result.success(
      fastFileSearchTree.findSegment(key + providerName(dir, fileName))?.let { cachedFile -> toExternalFile(cachedFile) }
    )
  }

  @Synchronized
  override fun getLength(file: AbstractFile): Long = find(file)?.length() ?: 0L

  @Synchronized
  override fun listFilesOrError(dir: AbstractFile): Result<List<AbstractFile>> {
    if (dir.isFileHandle()) {
      return Result.success(emptyList())
    }

    val key = keyOf(dir)
      ?: return Result.failure(FsafException.NotFound(dir.getFullPath()))

    if (key.isNotEmpty() && fastFileSearchTree.findSegment(key) == null) {
      return Result.failure(FsafException.NotFound(dir.getFullPath()))
    }

    return Result.success(children(key).map { (_, cachedFile) -> toExternalFile(cachedFile) })
  }

  @Synchronized
  override fun lastModified(file: AbstractFile): Long = find(file)?.lastModified() ?: 0L

  /** The snapshot's entry for [file] if it's a file */
  private fun cachedFileOrError(file: AbstractFile): Result<CachingDocumentFile> {
    val cachedFile = find(file)
      ?: return Result.failure(FsafException.NotFound(file.getFullPath()))

    if (!cachedFile.isFile()) {
      return Result.failure(FsafException.NotAFile(cachedFile.uri().toString()))
    }

    return Result.success(cachedFile)
  }

  private fun deleteDocumentOrError(cachedFile: CachingDocumentFile): Result<Unit> {
    return fsafCatching(cachedFile.uri().toString()) {
      if (!DocumentsContract.deleteDocument(appContext.contentResolver, cachedFile.uri())) {
        throw FsafException.Failed("The provider didn't delete ${cachedFile.uri()}")
      }
    }
  }

  /**
   * Key of [file] relative to the snapshot root ([] for the root itself), or null if [file] is not
   * inside the snapshot.
   * */
  private fun keyOf(file: AbstractFile): List<String>? {
    val rootKey = keyOfRoot(file)
      ?: return null

    val segments = providerSegments(file.getFileRoot<CachingDocumentFile>().holder, file.getFileSegments())
    return rootKey + segments.map { segment -> segment.name }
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
    return newExternalFile(getFileRoot(), segments)
  }

  private fun toExternalFile(cachedFile: CachingDocumentFile): ExternalFile {
    val innerRoot: Root<CachingDocumentFile> = if (cachedFile.isFile()) {
      Root.FileRoot(cachedFile, cachedFile.name() ?: "")
    } else {
      Root.DirRoot(cachedFile)
    }

    return newExternalFile(innerRoot)
  }
}
