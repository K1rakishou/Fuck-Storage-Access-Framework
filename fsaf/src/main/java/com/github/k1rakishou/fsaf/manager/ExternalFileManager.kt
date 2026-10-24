package com.github.k1rakishou.fsaf.manager

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.github.k1rakishou.fsaf.BadPathSymbolResolutionStrategy
import com.github.k1rakishou.fsaf.FileManager
import com.github.k1rakishou.fsaf.FsafException
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.document_file.SnapshotDocumentFile
import com.github.k1rakishou.fsaf.extensions.getMimeFromFilename
import com.github.k1rakishou.fsaf.extensions.splitIntoSegments
import com.github.k1rakishou.fsaf.file.*
import com.github.k1rakishou.fsaf.manager.base_directory.DirectoryManager
import com.github.k1rakishou.fsaf.util.CreateLocks
import com.github.k1rakishou.fsaf.util.SAFHelper
import com.github.k1rakishou.fsaf.util.StorageLocations
import com.github.k1rakishou.fsaf.util.fsafCatching
import java.io.FileDescriptor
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
  protected val badPathSymbolResolutionStrategy: BadPathSymbolResolutionStrategy =
    BadPathSymbolResolutionStrategy.ReplaceBadSymbols,
  @Suppress("unused") private val directoryManager: DirectoryManager,
  protected val pathBasedDocumentIdAuthorities: Set<String> =
    FileManager.DEFAULT_PATH_BASED_DOCUMENT_ID_AUTHORITIES,
  protected val fatFileNameAuthorities: Set<String> = FileManager.DEFAULT_FAT_FILE_NAME_AUTHORITIES
) : BaseFileManager {
  private val mimeTypeMap = MimeTypeMap.getSingleton()

  override fun createOrError(baseDir: AbstractFile): Result<ExternalFile> {
    return createOrError(baseDir, emptyList())
  }

  /**
   * Creates [baseDir] (including its own segments) with [segments] appended to it, like mkdirs()
   * for both directories and files. Existing files/directories are reused.
   * */
  override fun createOrError(baseDir: AbstractFile, segments: List<Segment>): Result<ExternalFile> {
    val root = baseDir.getFileRoot<CachingDocumentFile>()
    @Suppress("NAME_SHADOWING")
    val segments = providerSegments(root.holder, baseDir.getFileSegments() + segments)

    if (segments.isEmpty()) {
      // Nothing to create, the root itself can only be used if it exists
      resolveOrError(baseDir)
        .getOrElse { error -> return Result.failure(error) }
        ?: return Result.failure(FsafException.NotFound(baseDir.getFullPath()))

      return Result.success(baseDir as ExternalFile)
    }

    if (root is Root.FileRoot) {
      return Result.failure(FsafException.NotADirectory(root.holder.uri().toString()))
    }

    // Before creating anything, so that a rejected path doesn't leave half of its directories behind
    invalidFileName(baseDir, segments.map { segment -> segment.name })
      ?.let { error -> return Result.failure(error) }

    if (isPathBased(root.holder) && segments.size > 1) {
      // One query when the whole thing already exists (the common case)
      val existing = SAFHelper.findDeepFileOrError(
        appContext,
        root.holder.uri(),
        segments,
        pathBasedDocumentIdAuthorities
      ).getOrElse { error -> return Result.failure(error) }

      if (existing != null && existing.isFile() == segments.last().isFileName) {
        return Result.success(toExternalFile(existing, segments.last()))
      }
    }

    var current: CachingDocumentFile = root.holder

    for ((index, segment) in segments.withIndex()) {
      val parent = current

      // Looking up and creating must be atomic, otherwise two threads may both see the segment
      // as missing and both create it. Keyed by the document itself, not its uri: the same
      // directory has different uris when reached through different trees.
      val parentKey = parent.uri().authority + '/' + SAFHelper.documentIdOf(parent.uri())
      val segmentFile = CreateLocks.withLock(parentKey, segment.name) {
        findChildOrError(parent, segment.name).fold(
          onSuccess = { found -> if (found != null) Result.success(found) else createChildOrError(parent, segment) },
          onFailure = { error -> Result.failure(error) }
        )
      }.getOrElse { error -> return Result.failure(error) }

      // Found documents know their type already, a just created one is what we asked for (asking it
      // would cost an IPC)
      val isFile = if (segmentFile is SnapshotDocumentFile) segmentFile.isFile() else segment.isFileName
      val isLast = index == segments.lastIndex

      if (!isLast && isFile) {
        return Result.failure(FsafException.NotADirectory(segmentFile.uri().toString()))
      }

      if (isLast && isFile != segment.isFileName) {
        val uri = segmentFile.uri().toString()
        return Result.failure(if (segment.isFileName) FsafException.NotAFile(uri) else FsafException.NotADirectory(uri))
      }

      current = segmentFile
    }

    val lastSegment = segments.last()
    val newRoot = if (lastSegment.isFileName) {
      Root.FileRoot(current, lastSegment.name)
    } else {
      Root.DirRoot(current)
    }

    return Result.success(newExternalFile(newRoot))
  }

  /**
   * Creates [segment] directly inside [parentDir] (which must not have segments) without checking
   * whether it already exists: one IPC call. Only use this when [parentDir] is known to not contain
   * [segment], otherwise the provider creates a "name (1)" duplicate.
   * */
  internal fun createNewOrError(parentDir: AbstractFile, segment: Segment): Result<ExternalFile> {
    check(parentDir.getFileSegments().isEmpty()) { "createNew() parentDir must not have segments" }
    val parent = parentDir.getFileRoot<CachingDocumentFile>().holder
    @Suppress("NAME_SHADOWING")
    val segment = providerSegments(parent, listOf(segment)).single()

    invalidFileName(parentDir, listOf(segment.name))
      ?.let { error -> return Result.failure(error) }
    val newUri = createDocumentOrError(parent, segment)
      .getOrElse { error -> return Result.failure(error) }

    val documentFile = toDocumentFile(newUri, segment)
      ?: return Result.failure(FsafException.Failed("Couldn't create a DocumentFile out of $newUri"))

    val newRoot: Root<CachingDocumentFile> = if (segment.isFileName) {
      Root.FileRoot(CachingDocumentFile(appContext, documentFile), segment.name)
    } else {
      Root.DirRoot(CachingDocumentFile(appContext, documentFile))
    }

    return Result.success(newExternalFile(newRoot))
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

  override fun deleteOrError(file: AbstractFile): Result<Unit> {
    val document = resolveOrError(file)
      .getOrElse { error -> return Result.failure(error) }
      // Already deleted
      ?: return Result.success(Unit)

    return deleteDocumentOrError(document.uri())
  }

  override fun deleteContentOrError(dir: AbstractFile): Result<Unit> {
    val document = resolveOrError(dir)
      .getOrElse { error -> return Result.failure(error) }
      ?: return Result.failure(FsafException.NotFound(dir.getFullPath()))

    if (!document.isDirectory()) {
      return Result.failure(FsafException.NotADirectory(document.uri().toString()))
    }

    val children = SAFHelper.listFilesOrError(appContext, document.uri())
      .getOrElse { error -> return Result.failure(error) }

    for (child in children) {
      deleteDocumentOrError(child.uri())
        .onFailure { error -> return Result.failure(error) }
    }

    return Result.success(Unit)
  }

  override fun getInputStreamOrError(file: AbstractFile): Result<InputStream> {
    val uri = fileUriForStreamOrError(file)
      .getOrElse { error -> return Result.failure(error) }

    return openOrError(uri) { appContext.contentResolver.openInputStream(uri) }
  }

  override fun getOutputStreamOrError(file: AbstractFile): Result<OutputStream> {
    val uri = fileUriForStreamOrError(file)
      .getOrElse { error -> return Result.failure(error) }

    // "wt" because plain "w" (the default) doesn't truncate the file on some providers
    return openOrError(uri) { appContext.contentResolver.openOutputStream(uri, "wt") }
  }

  override fun getNameOrError(file: AbstractFile): Result<String> {
    val segments = file.getFileSegments()
    if (segments.isNotEmpty() && segments.last().isFileName) {
      return Result.success(providerName(file, segments.last().name))
    }

    if (segments.isEmpty()) {
      val holder = file.getFileRoot<CachingDocumentFile>().holder
      val name = holder.name()
        ?: return Result.failure(FsafException.NotFound(holder.uri().toString()))

      return Result.success(name)
    }

    val document = resolveOrError(file)
      .getOrElse { error -> return Result.failure(error) }
      ?: return Result.failure(FsafException.NotFound(file.getFullPath()))

    val name = document.name()
      ?: return Result.failure(FsafException.Failed("The provider returned no name for ${document.uri()}"))

    return Result.success(name)
  }

  override fun flattenSegmentsOrError(file: AbstractFile): Result<AbstractFile?> {
    val segments = file.getFileSegments()
    if (segments.isEmpty()) {
      // File already has no segments, nothing to do
      return Result.success(file)
    }

    return findDeepOrError(file.getFileRoot<CachingDocumentFile>().holder, segments)
      .map { document -> document?.let { toExternalFile(it) } }
  }

  override fun findFileOrError(dir: AbstractFile, fileName: String): Result<AbstractFile?> {
    if (dir.isFileHandle()) {
      // Like java.io.File: a file has no children
      return Result.success(null)
    }

    val root = dir.getFileRoot<CachingDocumentFile>()
    return findDeepOrError(root.holder, dir.getFileSegments() + DirectorySegment(fileName))
      .map { document -> document?.let { toExternalFile(it) } }
  }

  override fun getLength(file: AbstractFile): Long = resolve(file)?.length() ?: 0L

  override fun listFilesOrError(dir: AbstractFile): Result<List<AbstractFile>> {
    if (dir.isFileHandle()) {
      // Like java.io.File: a file has no children
      return Result.success(emptyList())
    }

    val dirUri = if (dir.getFileSegments().isEmpty()) {
      // Listing a directory that doesn't exist fails by itself, no need to check first
      dir.getFileRoot<CachingDocumentFile>().holder.uri()
    } else {
      val document = resolveOrError(dir)
        .getOrElse { error -> return Result.failure(error) }
        ?: return Result.failure(FsafException.NotFound(dir.getFullPath()))

      if (!document.isDirectory()) {
        return Result.success(emptyList())
      }

      document.uri()
    }

    return SAFHelper.listFilesOrError(appContext, dirUri)
      .map { documents -> documents.map { document -> toExternalFile(document) } }
  }

  override fun lastModified(file: AbstractFile): Long {
    return resolve(file)?.lastModified() ?: 0L
  }

  override fun getParcelFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode
  ): Result<ParcelFileDescriptor> {
    val uri = fileUriForStreamOrError(file)
      .getOrElse { error -> return Result.failure(error) }

    return openOrError(uri) { appContext.contentResolver.openFileDescriptor(uri, fileDescriptorMode.mode) }
  }

  override fun <T> withFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode,
    func: (FileDescriptor) -> T
  ): Result<T> {
    // map(), not mapCatching(): exceptions thrown by func are the caller's
    return getParcelFileDescriptorOrError(file, fileDescriptorMode)
      .map { parcelFileDescriptor -> parcelFileDescriptor.use { pfd -> func(pfd.fileDescriptor) } }
  }

  /**
   * Creates [segment] inside [parent]. Must be called under [CreateLocks] after making sure it
   * doesn't exist yet.
   * */
  private fun createChildOrError(parent: CachingDocumentFile, segment: Segment): Result<CachingDocumentFile> {
    val newUri = createDocumentOrError(parent, segment)
      .getOrElse { error -> return Result.failure(error) }

    if (isPathBased(parent) && wasRenamedByProvider(parent, segment, newUri)) {
      // Another process created the same name at the same time and the provider gave ours a
      // "name (1)" name. Use theirs and get rid of ours.
      val existing = findChildOrError(parent, segment.name).getOrNull()
      if (existing != null) {
        Log.w(TAG, "create() ${segment.name} was created concurrently by someone else, using theirs")
        deleteDocumentOrError(newUri)
        return Result.success(existing)
      }

      // Otherwise the provider changed the name for its own reasons (e.g. characters it doesn't
      // allow), keep what it created
    }

    val createdFile = toDocumentFile(newUri, segment)
      ?: return Result.failure(FsafException.Failed("Couldn't create a DocumentFile out of $newUri"))

    return Result.success(CachingDocumentFile(appContext, createdFile))
  }

  private fun createDocumentOrError(parent: CachingDocumentFile, segment: Segment): Result<Uri> {
    val mimeType = if (segment.isFileName) {
      mimeTypeMap.getMimeFromFilename(segment.name)
    } else {
      DocumentsContract.Document.MIME_TYPE_DIR
    }

    return fsafCatching(parent.uri().toString()) {
      DocumentsContract.createDocument(appContext.contentResolver, parent.uri(), mimeType, segment.name)
        ?: throw FsafException.Failed("The provider didn't create ${segment.name} in ${parent.uri()}")
    }
  }

  private fun deleteDocumentOrError(uri: Uri): Result<Unit> {
    return fsafCatching(uri.toString()) {
      if (!DocumentsContract.deleteDocument(appContext.contentResolver, uri)) {
        throw FsafException.Failed("The provider didn't delete $uri")
      }
    }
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
      for (child in SAFHelper.listFilesOrError(appContext, queue.poll()!!).getOrDefault(emptyList())) {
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
   * [FsafException.InvalidFileName] if [dir]'s provider would change any of [names] when creating
   * them (see [fatFileNameAuthorities]) and the strategy is
   * [BadPathSymbolResolutionStrategy.ThrowAnException], null if they're fine.
   * */
  internal fun invalidFileName(dir: AbstractFile, names: Collection<String>): FsafException.InvalidFileName? {
    if (badPathSymbolResolutionStrategy != BadPathSymbolResolutionStrategy.ThrowAnException) {
      // Either replaced already (ReplaceBadSymbols) or left to the provider (Ignore)
      return null
    }

    val authority = dir.getFileRoot<CachingDocumentFile>().holder.uri().authority
    if (authority !in fatFileNameAuthorities) {
      return null
    }

    for (name in names) {
      val invalidChars = SAFHelper.invalidFatFileNameChars(name)
      if (invalidChars.isNotEmpty()) {
        val shown = invalidChars.joinToString { ch ->
          if (ch.isISOControl()) "\\u%04x".format(ch.code) else "'$ch'"
        }

        return FsafException.InvalidFileName(
          name,
          "\"$name\" contains characters that $authority doesn't allow in file names ($shown)"
        )
      }
    }

    return null
  }

  /**
   * Uri of [file] if it's a file. Neither existence nor permissions are checked here: opening the
   * stream checks both anyway, and checking them first would cost a query and a binder call to the
   * system for every stream (see [openOrError]).
   * */
  private fun fileUriForStreamOrError(file: AbstractFile): Result<Uri> {
    val root = file.getFileRoot<CachingDocumentFile>()

    val isFile: Boolean
    val uri: Uri

    if (file.getFileSegments().isEmpty()) {
      // A document never changes its type, so the root knows whether it's a file (a FileRoot is one
      // by definition, asking a just created document would cost a query)
      isFile = root is Root.FileRoot || root.holder.isFile()
      uri = root.holder.uri()
    } else {
      val document = resolveOrError(file)
        .getOrElse { error -> return Result.failure(error) }
        ?: return Result.failure(FsafException.NotFound(file.getFullPath()))

      isFile = document.isFile()
      uri = document.uri()
    }

    if (!isFile) {
      return Result.failure(FsafException.NotAFile(uri.toString()))
    }

    return Result.success(uri)
  }

  /**
   * Opens a stream (or file descriptor) of [uri] with [open]. Fails with
   * [FsafException.NotFound] when the document doesn't exist (anymore) and with
   * [FsafException.NoPermission] when the app has no permission for it.
   * */
  protected fun <T : Any> openOrError(uri: Uri, open: () -> T?): Result<T> {
    return fsafCatching(uri.toString()) {
      open() ?: throw FsafException.Failed("The provider returned nothing for $uri")
    }
  }

  /**
   * Looks the file up on the provider with fresh info (one query for path-based providers, one
   * directory listing per segment otherwise). Succeeds with null if it does not exist.
   * */
  private fun resolveOrError(file: AbstractFile): Result<SnapshotDocumentFile?> {
    return findDeepOrError(file.getFileRoot<CachingDocumentFile>().holder, file.getFileSegments())
  }

  /** [resolveOrError] for queries, which treat any failure as "doesn't exist" */
  private fun resolve(file: AbstractFile): SnapshotDocumentFile? = resolveOrError(file).getOrNull()

  private fun findDeepOrError(parent: CachingDocumentFile, segments: List<Segment>): Result<SnapshotDocumentFile?> {
    if (segments.isEmpty()) {
      return SAFHelper.queryDocumentOrError(appContext, parent.uri())
    }

    return SAFHelper.findDeepFileOrError(
      appContext,
      parent.uri(),
      providerSegments(parent, segments),
      pathBasedDocumentIdAuthorities
    )
  }

  private fun findChildOrError(parent: CachingDocumentFile, name: String): Result<SnapshotDocumentFile?> {
    return findDeepOrError(parent, listOf(DirectorySegment(name)))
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

    return newExternalFile(innerRoot)
  }

  /**
   * Every [ExternalFile] the managers return is created here, so that its clones handle names the
   * same way this manager does (see [BadPathSymbolResolutionStrategy.ReplaceBadSymbols]).
   * */
  internal fun newExternalFile(root: Root<CachingDocumentFile>, segments: List<Segment> = emptyList()): ExternalFile {
    return ExternalFile(
      appContext,
      root,
      segments,
      replacesInvalidFileNameChars = replacesInvalidFileNameChars(root.holder.uri().authority)
    )
  }

  private fun replacesInvalidFileNameChars(authority: String?): Boolean {
    return badPathSymbolResolutionStrategy == BadPathSymbolResolutionStrategy.ReplaceBadSymbols &&
      authority in fatFileNameAuthorities
  }

  /**
   * [segments] the way they end up as document names inside [dir] (see
   * [BadPathSymbolResolutionStrategy.ReplaceBadSymbols]). Files created by this manager already
   * have such names, this also covers names passed in directly (e.g. `create(dir, segments)`).
   * */
  protected fun providerSegments(dir: CachingDocumentFile, segments: List<Segment>): List<Segment> {
    if (!replacesInvalidFileNameChars(dir.uri().authority)) {
      return segments
    }

    return SAFHelper.replaceInvalidFatFileNameChars(segments)
  }

  /** [providerSegments] for a single name inside [dir] */
  internal fun providerName(dir: AbstractFile, name: String): String {
    if (!replacesInvalidFileNameChars(dir.getFileRoot<CachingDocumentFile>().holder.uri().authority)) {
      return name
    }

    return SAFHelper.replaceInvalidFatFileNameChars(name)
  }

  companion object {
    private const val TAG = "ExternalFileManager"
  }
}
