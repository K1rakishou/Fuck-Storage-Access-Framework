package com.github.k1rakishou.fsaf.manager

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.github.k1rakishou.fsaf.InvalidFileNameException
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.document_file.SnapshotDocumentFile
import com.github.k1rakishou.fsaf.extensions.getMimeFromFilename
import com.github.k1rakishou.fsaf.extensions.splitIntoSegments
import com.github.k1rakishou.fsaf.file.*
import com.github.k1rakishou.fsaf.manager.base_directory.DirectoryManager
import com.github.k1rakishou.fsaf.util.CreateLocks
import com.github.k1rakishou.fsaf.util.SAFHelper
import com.github.k1rakishou.fsaf.util.StorageLocations
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque

/**
 * Provide an API to work with SAF files.
 *
 * Every operation resolves the file on the provider (no stale cached state). Things that may change
 * over time (existence, length, last modified, permissions) are always queried fresh. The file type
 * and name of a file without segments are taken from its root since a document never changes its
 * type (e.g. [isFile] of a deleted file that came from [listFiles] still returns true, just like
 * [isFile] of a deleted file always did).
 * */
open class ExternalFileManager(
  protected val appContext: Context,
  @Suppress("unused") private val directoryManager: DirectoryManager,
  protected val pathBasedDocumentIdAuthorities: Set<String> =
    SAFHelper.PATH_BASED_DOCUMENT_ID_AUTHORITIES,
  protected val fatFileNameAuthorities: Set<String> = SAFHelper.FAT_FILE_NAME_AUTHORITIES
) : BaseFileManager {
  private val mimeTypeMap = MimeTypeMap.getSingleton()

  override fun create(baseDir: AbstractFile): AbstractFile? {
    return create(baseDir, emptyList())
  }

  /**
   * Creates [baseDir] (including its own segments) with [segments] appended to it, like mkdirs()
   * for both directories and files. Existing files/directories are reused.
   *
   * @throws InvalidFileNameException if the provider would change one of the names, see
   * [InvalidFileNameException]. Nothing is created then.
   * */
  override fun create(baseDir: AbstractFile, segments: List<Segment>): ExternalFile? {
    val root = baseDir.getFileRoot<CachingDocumentFile>()
    @Suppress("NAME_SHADOWING")
    val segments = baseDir.getFileSegments() + segments

    if (segments.isEmpty()) {
      if (exists(baseDir)) {
        return baseDir as ExternalFile
      }

      throw IllegalStateException("create() Segments are empty and " +
        "baseDir (${baseDir.getFullPath()}) does not exist")
    }

    check(root !is Root.FileRoot) {
      "create() root is already FileRoot, cannot append anything anymore, " +
        "root = ${root.holder.uri()}, " +
        "segments = ${segments.joinToString()}"
    }

    // Before creating anything, so that a rejected path doesn't leave half of its directories behind
    checkFileNames(baseDir, segments.map { segment -> segment.name })

    if (isPathBased(root.holder) && segments.size > 1) {
      // One query when the whole thing already exists (the common case)
      val existing = SAFHelper.findDeepFile(
        appContext,
        root.holder.uri(),
        segments,
        pathBasedDocumentIdAuthorities
      )

      if (existing != null && existing.isFile() == segments.last().isFileName) {
        return toExternalFile(existing, segments.last())
      }
    }

    var newFile: CachingDocumentFile? = null

    for (segment in segments) {
      val innerFile = newFile ?: root.holder

      // Looking up and creating must be atomic, otherwise two threads may both see the segment
      // as missing and both create it. Keyed by the document itself, not its uri: the same
      // directory has different uris when reached through different trees.
      val parentKey = innerFile.uri().authority + '/' + SAFHelper.documentIdOf(innerFile.uri())
      val segmentFile = CreateLocks.withLock(parentKey, segment.name) {
        findChild(innerFile, segment.name) ?: createChild(innerFile, segment)
      }

      if (segmentFile == null) {
        return null
      }

      // Found documents know their type already, a just created one is what we asked for (asking it
      // would cost an IPC)
      val isFile = if (segmentFile is SnapshotDocumentFile) segmentFile.isFile() else segment.isFileName
      if (isFile) {
        // Ignore any left segments (which we shouldn't have) after encountering fileName
        // segment
        return ExternalFile(
          appContext,
          Root.FileRoot(segmentFile, segment.name)
        )
      }

      newFile = segmentFile
    }

    if (newFile == null) {
      Log.e(TAG, "create() result file is null")
      return null
    }

    val lastSegment = segments.last()
    val isLastSegmentFilename = lastSegment.isFileName

    val newRoot = if (isLastSegmentFilename) {
      Root.FileRoot(newFile, lastSegment.name)
    } else {
      Root.DirRoot(newFile)
    }

    return ExternalFile(
      appContext,
      newRoot
    )
  }

  /**
   * Creates [segment] directly inside [parentDir] (which must not have segments) without checking
   * whether it already exists: one IPC call. Only use this when [parentDir] is known to not contain
   * [segment], otherwise the provider creates a "name (1)" duplicate.
   * */
  internal fun createNew(parentDir: AbstractFile, segment: Segment): ExternalFile? {
    check(parentDir.getFileSegments().isEmpty()) { "createNew() parentDir must not have segments" }
    checkFileNames(parentDir, listOf(segment.name))
    val parent = parentDir.getFileRoot<CachingDocumentFile>().holder

    val mimeType = if (segment.isFileName) {
      mimeTypeMap.getMimeFromFilename(segment.name)
    } else {
      DocumentsContract.Document.MIME_TYPE_DIR
    }

    val newUri = DocumentsContract.createDocument(
      appContext.contentResolver,
      parent.uri(),
      mimeType,
      segment.name
    )

    if (newUri == null) {
      Log.e(TAG, "createNew() createDocument returned null, parent = ${parent.uri()}, name = ${segment.name}")
      return null
    }

    val documentFile = toDocumentFile(newUri, segment)
      ?: return null

    val newRoot: Root<CachingDocumentFile> = if (segment.isFileName) {
      Root.FileRoot(CachingDocumentFile(appContext, documentFile), segment.name)
    } else {
      Root.DirRoot(CachingDocumentFile(appContext, documentFile))
    }

    return ExternalFile(appContext, newRoot)
  }

  override fun exists(file: AbstractFile): Boolean = resolve(file) != null

  override fun isFile(file: AbstractFile): Boolean {
    if (file.getFileSegments().isEmpty()) {
      return file.getFileRoot<CachingDocumentFile>().holder.isFile()
    }

    return resolve(file)?.isFile() ?: false
  }

  override fun isDirectory(file: AbstractFile): Boolean {
    if (file.getFileSegments().isEmpty()) {
      return file.getFileRoot<CachingDocumentFile>().holder.isDirectory()
    }

    return resolve(file)?.isDirectory() ?: false
  }

  override fun canRead(file: AbstractFile): Boolean = resolve(file)?.canRead() ?: false

  override fun canWrite(file: AbstractFile): Boolean = resolve(file)?.canWrite() ?: false

  override fun getSegmentNames(file: AbstractFile): List<String> {
    return file.getFullPath().splitIntoSegments()
  }

  override fun delete(file: AbstractFile): Boolean {
    val documentFile = resolve(file)
      // Already deleted
      ?: return true

    return documentFile.delete()
  }

  override fun deleteContent(dir: AbstractFile): Boolean {
    val documentFile = resolve(dir)
      ?: return false

    if (!documentFile.isDirectory()) {
      Log.e(TAG, "deleteContent() Only directories are supported (files can't have contents anyway)")
      return false
    }

    val filesInDirectory = SAFHelper.listFilesFast(appContext, documentFile.uri(), false)

    // This may delete only some files and leave other but at least you will know that something
    // went wrong (just don't forget to check the result)
    return filesInDirectory.all { file -> file.delete() }
  }

  override fun getInputStream(file: AbstractFile): InputStream? {
    val uri = fileUriForStream(file, "getInputStream()")
      ?: return null

    return openStream("getInputStream()", uri) {
      appContext.contentResolver.openInputStream(uri)
    }
  }

  override fun getOutputStream(file: AbstractFile): OutputStream? {
    val uri = fileUriForStream(file, "getOutputStream()")
      ?: return null

    return openStream("getOutputStream()", uri) {
      // "wt" because plain "w" (the default) doesn't truncate the file on some providers
      appContext.contentResolver.openOutputStream(uri, "wt")
    }
  }

  override fun getName(file: AbstractFile): String? {
    val segments = file.getFileSegments()
    if (segments.isNotEmpty() && segments.last().isFileName) {
      return segments.last().name
    }

    if (segments.isEmpty()) {
      return file.getFileRoot<CachingDocumentFile>().holder.name()
    }

    val documentFile = resolve(file)
      ?: throw IllegalStateException("getName() file does not exist, path = ${file.getFullPath()}")

    return documentFile.name()
  }

  override fun flattenSegments(file: AbstractFile): AbstractFile? {
    val segments = file.getFileSegments()
    if (segments.isEmpty()) {
      // File already has no segments, nothing to do
      return file
    }

    val documentFile = findDeep(file.getFileRoot<CachingDocumentFile>().holder, segments)
      ?: return null

    return toExternalFile(documentFile)
  }

  override fun findFile(dir: AbstractFile, fileName: String): ExternalFile? {
    val root = dir.getFileRoot<CachingDocumentFile>()
    val segments = dir.getFileSegments()

    if (dir.isFileHandle()) {
      // Like java.io.File: a file has no children
      return null
    }

    val documentFile = findDeep(root.holder, segments + DirectorySegment(fileName))
      ?: return null

    return toExternalFile(documentFile)
  }

  override fun getLength(file: AbstractFile): Long = resolve(file)?.length() ?: 0L

  override fun listFiles(dir: AbstractFile): List<ExternalFile> {
    val root = dir.getFileRoot<CachingDocumentFile>()
    if (dir.isFileHandle()) {
      // Like java.io.File: a file has no children
      return emptyList()
    }

    val dirUri = if (dir.getFileSegments().isEmpty()) {
      // Listing a directory that doesn't exist just returns nothing, no need to check first
      root.holder.uri()
    } else {
      resolve(dir)?.uri()
        ?: return emptyList()
    }

    return SAFHelper.listFilesFast(appContext, dirUri, false)
      .map { snapshotFile -> toExternalFile(snapshotFile) }
  }

  override fun lastModified(file: AbstractFile): Long {
    return resolve(file)?.lastModified() ?: 0L
  }

  override fun getParcelFileDescriptor(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode
  ): ParcelFileDescriptor? {
    val uri = if (file.getFileSegments().isEmpty()) {
      file.getFileRoot<CachingDocumentFile>().holder.uri()
    } else {
      val documentFile = resolve(file)
      if (documentFile == null) {
        Log.e(TAG, "getParcelFileDescriptor() file does not exist, path = ${file.getFullPath()}")
        return null
      }

      documentFile.uri()
    }

    return appContext.contentResolver.openFileDescriptor(uri, fileDescriptorMode.mode)
  }

  override fun <T> withFileDescriptor(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode,
    func: (FileDescriptor) -> T?
  ): T? {
    if (isDirectory(file)) {
      Log.e(TAG, "withFileDescriptor() only works with files ")
      return null
    }

    val parcelFileDescriptor = getParcelFileDescriptor(file, fileDescriptorMode)
      ?: throw IllegalStateException(
        "withFileDescriptor() Could not get ParcelFileDescriptor for ${file.getFullPath()}"
      )

    return parcelFileDescriptor.use { pfd -> func(pfd.fileDescriptor) }
  }

  /**
   * Creates [segment] inside [parent]. Must be called under [CreateLocks] after making sure it
   * doesn't exist yet.
   * */
  private fun createChild(parent: CachingDocumentFile, segment: Segment): CachingDocumentFile? {
    val mimeType = if (segment.isFileName) {
      mimeTypeMap.getMimeFromFilename(segment.name)
    } else {
      DocumentsContract.Document.MIME_TYPE_DIR
    }

    val newUri = DocumentsContract.createDocument(
      appContext.contentResolver,
      parent.uri(),
      mimeType,
      segment.name
    )

    if (newUri == null) {
      Log.e(
        TAG, "create() DocumentsContract.createDocument returned null, " +
          "file.uri = ${parent.uri()}, segment.name = ${segment.name}"
      )
      return null
    }

    if (isPathBased(parent) && wasRenamedByProvider(parent, segment, newUri)) {
      // Another process created the same name at the same time and the provider gave ours a
      // "name (1)" name. Use theirs and get rid of ours.
      val existing = findChild(parent, segment.name)
      if (existing != null) {
        Log.w(TAG, "create() ${segment.name} was created concurrently by someone else, using theirs")
        DocumentsContract.deleteDocument(appContext.contentResolver, newUri)
        return existing
      }

      // Otherwise the provider changed the name for its own reasons (e.g. characters it doesn't
      // allow), keep what it created
    }

    val createdFile = toDocumentFile(newUri, segment)

    if (createdFile == null) {
      Log.e(TAG, "create() Couldn't create DocumentFile out of uri, directoryUri = ${newUri}")
      return null
    }

    return CachingDocumentFile(appContext, createdFile)
  }

  /**
   * For path-based document ids the id of the created document tells us its name without a query.
   * */
  private fun wasRenamedByProvider(
    parent: CachingDocumentFile,
    segment: Segment,
    newUri: android.net.Uri
  ): Boolean {
    return try {
      val expectedId = SAFHelper.buildChildDocumentId(SAFHelper.documentIdOf(parent.uri()), listOf(segment.name))
      DocumentsContract.getDocumentId(newUri) != expectedId
    } catch (error: IllegalArgumentException) {
      false
    }
  }

  /**
   * Looks the file up on the provider with fresh info (one query for path-based providers, one
   * directory listing per segment otherwise). Returns null if it does not exist.
   * */
  /**
   * True if [file] is strictly inside [dir] (anywhere below it). For path-based document ids this is
   * decided from the ids alone. For opaque ids the provider is asked for [file]'s path
   * (DocumentsContract.findDocumentPath), and if it can't tell, [dir] is searched.
   * */
  internal fun isInside(dir: ExternalFile, file: ExternalFile): Boolean {
    val authority = dir.getUri().authority
    if (authority != file.getUri().authority) {
      return false
    }

    if (authority in pathBasedDocumentIdAuthorities) {
      val dirLocation = StorageLocations.ofPathDocumentId(SAFHelper.documentIdOf(dir.getUri()))
      val fileLocation = StorageLocations.ofPathDocumentId(SAFHelper.documentIdOf(file.getUri()))

      if (dirLocation != null && fileLocation != null) {
        return fileLocation.isInside(dirLocation)
      }
    }

    // Opaque ids: the segments have to be resolved to real documents first
    val dirUri = resolvedUri(dir)
      ?: return false
    val fileUri = resolvedUri(file)
      ?: return false

    val dirId = SAFHelper.documentIdOf(dirUri)
    val fileId = SAFHelper.documentIdOf(fileUri)
    if (dirId == fileId) {
      return false
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      try {
        // Asked through dir's tree, so the path starts at that tree's root
        val path = DocumentsContract.findDocumentPath(
          appContext.contentResolver,
          SAFHelper.childDocumentUri(dirUri, fileId)
        )

        if (path != null) {
          return dirId in path.path.dropLast(1)
        }
      } catch (error: Exception) {
        // Optional for providers (UnsupportedOperationException), or file is outside dir's tree
        // (SecurityException). Searching dir below gives the answer either way.
        Log.d(TAG, "isInside() findDocumentPath failed, uri = $fileUri, error = ${error.message}")
      }
    }

    return containsDocument(dirUri, fileId)
  }

  /**
   * True if [a] and [b] are the same document. Without IPC when their keys match or ids are
   * path-based, otherwise files with segments are resolved first.
   * */
  internal fun isSameDocument(a: ExternalFile, b: ExternalFile): Boolean {
    if (a.documentKey == b.documentKey) {
      return true
    }

    val authority = a.getUri().authority
    if (authority != b.getUri().authority) {
      return false
    }

    // Path-based ids are built from the names, so different keys are different documents. The
    // same goes for two already resolved files.
    if (authority in pathBasedDocumentIdAuthorities) {
      return false
    }

    if (a.getFileSegments().isEmpty() && b.getFileSegments().isEmpty()) {
      return false
    }

    // From the same directory, different names lead to different documents. Only names that differ
    // in case alone may be the same document (case-insensitive providers), those are resolved.
    if (a.rootDocumentKey == b.rootDocumentKey) {
      val namesA = a.getFileSegments().map { segment -> segment.name }
      val namesB = b.getFileSegments().map { segment -> segment.name }

      val differOnlyInCase = namesA.size == namesB.size &&
        namesA.zip(namesB).all { (nameA, nameB) -> nameA.equals(nameB, ignoreCase = true) }

      if (!differOnlyInCase) {
        return false
      }
    }

    val uriA = resolvedUri(a)
      ?: return false
    val uriB = resolvedUri(b)
      ?: return false

    return SAFHelper.documentIdOf(uriA) == SAFHelper.documentIdOf(uriB)
  }

  private fun resolvedUri(file: ExternalFile): Uri? {
    if (file.getFileSegments().isEmpty()) {
      return file.getFileRoot<CachingDocumentFile>().holder.uri()
    }

    return resolve(file)?.uri()
  }

  /** Searches every directory below [dirUri] for [documentId]. One listing per directory. */
  private fun containsDocument(dirUri: Uri, documentId: String): Boolean {
    val queue = ArrayDeque<Uri>()
    queue.add(dirUri)

    while (queue.isNotEmpty()) {
      for (child in SAFHelper.listFilesFast(appContext, queue.poll()!!, false)) {
        if (SAFHelper.documentIdOf(child.uri()) == documentId) {
          return true
        }

        if (child.isDirectory()) {
          queue.add(child.uri())
        }
      }
    }

    return false
  }

  private fun toDocumentFile(newUri: Uri, segment: Segment): DocumentFile? {
    // fromTreeUri() only works for uris inside a tree, a directory may also be a plain document
    return if (segment.isFileName || !SAFHelper.isTreeUri(newUri)) {
      DocumentFile.fromSingleUri(appContext, newUri)
    } else {
      DocumentFile.fromTreeUri(appContext, newUri)
    }
  }

  /**
   * Throws [InvalidFileNameException] if [dir]'s provider would change any of [names] when creating
   * them (see [fatFileNameAuthorities]).
   * */
  internal fun checkFileNames(dir: AbstractFile, names: Collection<String>) {
    val authority = dir.getFileRoot<CachingDocumentFile>().holder.uri().authority
    if (authority !in fatFileNameAuthorities) {
      return
    }

    for (name in names) {
      val invalidChars = SAFHelper.invalidFatFileNameChars(name)
      if (invalidChars.isNotEmpty()) {
        val shown = invalidChars.joinToString { ch ->
          if (ch.isISOControl()) "\\u%04x".format(ch.code) else "'$ch'"
        }

        throw InvalidFileNameException(
          name,
          "\"$name\" contains characters that $authority doesn't allow in file names ($shown)"
        )
      }
    }
  }

  /**
   * Uri of [file] if it's a file. Neither existence nor permissions are checked here: opening the
   * stream checks both anyway, and checking them first would cost a query and a binder call to the
   * system for every stream (see [openStream]).
   * */
  private fun fileUriForStream(file: AbstractFile, caller: String): Uri? {
    val root = file.getFileRoot<CachingDocumentFile>()
    val segments = file.getFileSegments()

    val isFile: Boolean
    val uri: Uri

    if (segments.isEmpty()) {
      // A document never changes its type, so the root knows whether it's a file (a FileRoot is one
      // by definition, asking a just created document would cost a query)
      isFile = root is Root.FileRoot || root.holder.isFile()
      uri = root.holder.uri()
    } else {
      val documentFile = resolve(file)
      if (documentFile == null) {
        Log.e(TAG, "$caller file does not exist, path = ${file.getFullPath()}")
        return null
      }

      isFile = documentFile.isFile()
      uri = documentFile.uri()
    }

    if (!isFile) {
      Log.e(TAG, "$caller not a file, uri = $uri")
      return null
    }

    return uri
  }

  /**
   * Opens a stream with [open], returns null when the document doesn't exist (anymore) or the app
   * has no permission for it.
   * */
  protected fun <T> openStream(caller: String, uri: Uri, open: () -> T?): T? {
    return try {
      open()
    } catch (error: FileNotFoundException) {
      Log.e(TAG, "$caller document does not exist, uri = $uri, error = ${error.message}")
      null
    } catch (error: SecurityException) {
      Log.e(TAG, "$caller no permission, uri = $uri, error = ${error.message}")
      null
    } catch (error: IllegalArgumentException) {
      // Some providers (e.g. ExternalStorageProvider) report unknown documents this way
      Log.e(TAG, "$caller invalid document, uri = $uri, error = ${error.message}")
      null
    } catch (error: UnsupportedOperationException) {
      Log.e(TAG, "$caller not supported by the provider, uri = $uri, error = ${error.message}")
      null
    }
  }

  private fun resolve(file: AbstractFile): SnapshotDocumentFile? {
    val holder = file.getFileRoot<CachingDocumentFile>().holder
    val segments = file.getFileSegments()

    if (segments.isEmpty()) {
      return SAFHelper.queryDocument(appContext, holder.uri())
    }

    return findDeep(holder, segments)
  }

  private fun findDeep(parent: CachingDocumentFile, segments: List<Segment>): SnapshotDocumentFile? {
    if (segments.isEmpty()) {
      return SAFHelper.queryDocument(appContext, parent.uri())
    }

    return SAFHelper.findDeepFile(appContext, parent.uri(), segments, pathBasedDocumentIdAuthorities)
  }

  private fun findChild(parent: CachingDocumentFile, name: String): SnapshotDocumentFile? {
    return findDeep(parent, listOf(DirectorySegment(name)))
  }

  private fun isPathBased(file: CachingDocumentFile): Boolean {
    return file.uri().authority in pathBasedDocumentIdAuthorities
  }

  private fun toExternalFile(documentFile: SnapshotDocumentFile, lastSegment: Segment? = null): ExternalFile {
    val innerRoot: Root<CachingDocumentFile> = if (documentFile.isFile()) {
      Root.FileRoot(documentFile, documentFile.name() ?: lastSegment?.name ?: "")
    } else {
      Root.DirRoot(documentFile)
    }

    return ExternalFile(
      appContext,
      innerRoot
    )
  }

  companion object {
    private const val TAG = "ExternalFileManager"
  }
}
