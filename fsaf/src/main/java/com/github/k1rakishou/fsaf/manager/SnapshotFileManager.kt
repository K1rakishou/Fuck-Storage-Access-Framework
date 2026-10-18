package com.github.k1rakishou.fsaf.manager

import android.content.Context
import android.util.Log
import com.github.k1rakishou.fsaf.BadPathSymbolResolutionStrategy
import com.github.k1rakishou.fsaf.FastFileSearchTree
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

class SnapshotFileManager(
  appContext: Context,
  badPathSymbolResolutionStrategy: BadPathSymbolResolutionStrategy,
  directoryManager: DirectoryManager,
  private val fastFileSearchTree: FastFileSearchTree<CachingDocumentFile>,
  pathBasedDocumentIdAuthorities: Set<String> = SAFHelper.PATH_BASED_DOCUMENT_ID_AUTHORITIES
) : ExternalFileManager(
  appContext,
  badPathSymbolResolutionStrategy,
  directoryManager,
  pathBasedDocumentIdAuthorities
) {

  override fun create(baseDir: AbstractFile): AbstractFile? {
    val createdFile = super.create(baseDir)
    if (createdFile != null) {
      val result = fastFileSearchTree.insertSegments(
        createdFile.extractSegments(),
        createdFile.getFileRoot<CachingDocumentFile>().holder
      )

      check(result) { "Couldn't insert ${createdFile.getFullPath()} into fastFileSearchTree" }
    }

    return createdFile
  }

  override fun create(baseDir: AbstractFile, segments: List<Segment>): ExternalFile? {
    val createdFile = super.create(baseDir, segments)
    if (createdFile != null) {
      val result = fastFileSearchTree.insertSegments(
        createdFile.extractSegments(),
        createdFile.getFileRoot<CachingDocumentFile>().holder
      )

      check(result) { "Couldn't insert ${createdFile.getFullPath()} into fastFileSearchTree" }
    }

    return createdFile
  }

  override fun exists(file: AbstractFile): Boolean {
    return fastFileSearchTree.findSegment(file.extractSegments())?.exists() ?: false
  }

  override fun isFile(file: AbstractFile): Boolean {
    return fastFileSearchTree.findSegment(file.extractSegments())?.isFile() ?: false
  }

  override fun isDirectory(file: AbstractFile): Boolean {
    return fastFileSearchTree.findSegment(file.extractSegments())?.isDirectory() ?: false
  }

  override fun canRead(file: AbstractFile): Boolean {
    return fastFileSearchTree.findSegment(file.extractSegments())?.canRead() ?: false
  }

  override fun canWrite(file: AbstractFile): Boolean {
    return fastFileSearchTree.findSegment(file.extractSegments())?.canWrite() ?: false
  }

  override fun getSegmentNames(file: AbstractFile): List<String> {
    return file.getFullPath().splitIntoSegments()
  }

  override fun delete(file: AbstractFile): Boolean {
    val segments = file.extractSegments()

    val cachedFile = fastFileSearchTree.findSegment(segments)
      // Not in the snapshot, so it's already gone (same as the other managers)
      ?: return true

    if (!cachedFile.delete()) {
      return false
    }

    fastFileSearchTree.removeSegments(segments)
    return true
  }

  override fun deleteContent(dir: AbstractFile): Boolean {
    val cachedDir = fastFileSearchTree.findSegment(dir.extractSegments())
    if (cachedDir != null && !cachedDir.isDirectory()) {
      Log.e(
        TAG,
        "deleteContent() Only directories are supported (files can't have contents anyway)"
      )
      return false
    }

    // Only the direct children: deleting a directory deletes everything inside it. Collected
    // first so the tree isn't modified while it's being visited.
    val children = mutableListOf<CachingDocumentFile>()
    fastFileSearchTree.visitEverySegmentAfterPath(getSegmentNames(dir), false) { node ->
      node.getNodeValue()?.let { children += it }
    }

    var allSuccess = true

    for (child in children) {
      if (!child.delete()) {
        allSuccess = false
        continue
      }

      fastFileSearchTree.removeSegments(child.uri().toString().splitIntoSegments())
    }

    // This may delete only some files and leave other but at least you will know that something
    // went wrong (just don't forget to check the result)
    return allSuccess
  }

  override fun getInputStream(file: AbstractFile): InputStream? {
    val cachedFile = fastFileSearchTree.findSegment(file.extractSegments())
    if (cachedFile == null) {
      Log.e(TAG, "getInputStream() fastFileSearchTree.findSegment() returned null")
      return null
    }

    if (!cachedFile.exists()) {
      Log.e(TAG, "getInputStream() cachedFile does not exist, uri = ${cachedFile.uri()}")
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

  override fun getOutputStream(file: AbstractFile): OutputStream? {
    val cachedFile = fastFileSearchTree.findSegment(file.extractSegments())
    if (cachedFile == null) {
      Log.e(TAG, "getOutputStream() fastFileSearchTree.findSegment() returned null")
      return null
    }

    if (!cachedFile.exists()) {
      Log.e(TAG, "getOutputStream() cachedFile does not exist, uri = ${cachedFile.uri()}")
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

  override fun getName(file: AbstractFile): String? {
    return fastFileSearchTree.findSegment(file.extractSegments())?.name()
  }

  override fun flattenSegments(file: AbstractFile): AbstractFile? {
    val segments = file.extractSegments()
    if (segments.isEmpty()) {
      return file
    }

    val cachedFile = fastFileSearchTree.findSegment(segments)
      ?: return null

    val innerRoot = if (cachedFile.isFile()) {
      Root.FileRoot(cachedFile, cachedFile.name()!!)
    } else {
      Root.DirRoot(cachedFile)
    }

    return ExternalFile(
      appContext,
      badPathSymbolResolutionStrategy,
      innerRoot
    )
  }

  override fun findFile(dir: AbstractFile, fileName: String): ExternalFile? {
    val segments = dir.extractSegments() + fileName
    val cachedFile = fastFileSearchTree.findSegment(segments)
      ?: return null

    val innerRoot = if (cachedFile.isFile()) {
      Root.FileRoot(cachedFile, cachedFile.name()!!)
    } else {
      Root.DirRoot(cachedFile)
    }

    return ExternalFile(
      appContext,
      badPathSymbolResolutionStrategy,
      innerRoot
    )
  }

  override fun getLength(file: AbstractFile): Long {
    return fastFileSearchTree.findSegment(file.extractSegments())?.length() ?: 0L
  }

  override fun listFiles(dir: AbstractFile): List<ExternalFile> {
    val files = ArrayList<ExternalFile>(32)

    fastFileSearchTree.visitEverySegmentAfterPath(getSegmentNames(dir), false) { node ->
      node.getNodeValue()?.let { cachedFile ->
        val innerRoot = if (cachedFile.isFile()) {
          Root.FileRoot(cachedFile, cachedFile.name()!!)
        } else {
          Root.DirRoot(cachedFile)
        }

        files += ExternalFile(
          appContext,
          badPathSymbolResolutionStrategy,
          innerRoot
        )
      }
    }

    return files
  }

  override fun lastModified(file: AbstractFile): Long {
    return fastFileSearchTree.findSegment(file.extractSegments())?.lastModified() ?: 0L
  }

  private fun AbstractFile.extractSegments(): List<String> {
    return getSegmentNames(this)
  }

  companion object {
    private const val TAG = "SnapshotFileManager"
  }
}
