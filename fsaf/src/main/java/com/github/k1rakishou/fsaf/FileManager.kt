package com.github.k1rakishou.fsaf

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.CheckResult
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.extensions.copyInto
import com.github.k1rakishou.fsaf.extensions.extension
import com.github.k1rakishou.fsaf.extensions.splitIntoSegments
import com.github.k1rakishou.fsaf.file.*
import com.github.k1rakishou.fsaf.manager.BaseFileManager
import com.github.k1rakishou.fsaf.manager.ExternalFileManager
import com.github.k1rakishou.fsaf.manager.RawFileManager
import com.github.k1rakishou.fsaf.manager.SnapshotFileManager
import com.github.k1rakishou.fsaf.manager.base_directory.BaseDirectory
import com.github.k1rakishou.fsaf.manager.base_directory.DirectoryManager
import com.github.k1rakishou.fsaf.util.SAFHelper
import com.github.k1rakishou.fsaf.util.StorageLocation
import com.github.k1rakishou.fsaf.util.StorageLocations
import com.github.k1rakishou.fsaf.util.fsafCatching
import com.github.k1rakishou.fsaf.util.getOrNullThrowingInvalidName
import java.io.*
import java.util.*
import java.util.concurrent.ConcurrentHashMap


/**
 * [pathBasedDocumentIdAuthorities] are the authorities of DocumentsProviders whose document ids are
 * built from file paths (like ExternalStorageProvider's "primary:dir/file.txt"). For those, files
 * deep inside a directory are looked up with a single query instead of listing every directory on
 * the way, which is dramatically faster for large directories. Only add a provider here if its
 * document ids really are "<parent id>/<name>", otherwise lookups will fail.
 *
 * [fatFileNameAuthorities] are the authorities of DocumentsProviders that replace characters
 * invalid on FAT (`" * : < > ? \ |` and control characters) with '_' when creating a document (like
 * ExternalStorageProvider). [badPathSymbolResolutionStrategy] decides what happens with such names
 * there: by default they are replaced the same way, both when creating and when looking files up,
 * so "a:b.txt" consistently refers to "a_b.txt" (see [BadPathSymbolResolutionStrategy]).
 *
 * Operations that can fail return a [Result] whose failure is an [FsafException] (see
 * [BaseFileManager]). The old nullable/Boolean functions are deprecated wrappers.
 * */
class FileManager(
  private val appContext: Context,
  private val badPathSymbolResolutionStrategy: BadPathSymbolResolutionStrategy =
    BadPathSymbolResolutionStrategy.ReplaceBadSymbols,
  private val directoryManager: DirectoryManager = DirectoryManager(appContext),
  private val pathBasedDocumentIdAuthorities: Set<String> = DEFAULT_PATH_BASED_DOCUMENT_ID_AUTHORITIES,
  private val fatFileNameAuthorities: Set<String> = DEFAULT_FAT_FILE_NAME_AUTHORITIES
) : BaseFileManager {
  private val managers = ConcurrentHashMap<FileManagerId, BaseFileManager>()
  private val externalFileManager = ExternalFileManager(
    appContext,
    badPathSymbolResolutionStrategy,
    directoryManager,
    pathBasedDocumentIdAuthorities,
    fatFileNameAuthorities
  )
  private val rawFileManager: BaseFileManager = RawFileManager()

  init {
    addCustomFileManager(ExternalFile.FILE_MANAGER_ID, externalFileManager)
    addCustomFileManager(RawFile.FILE_MANAGER_ID, rawFileManager)
  }

  /**
   * Add your own custom file managers (like, maybe, TestFileManager or something like that?)
   * */
  fun addCustomFileManager(fileManagerId: FileManagerId, customManager: BaseFileManager) {
    if (managers.putIfAbsent(fileManagerId, customManager) != null) {
      Log.e(TAG, "FileManager with id ${fileManagerId} has already been added!")
    }
  }

  /**
   * It's not a good idea to use this method to remove standard file managers (externalFileManager
   * and rawFileManager) but you should use it to remove your own file managers.
   * */
  fun removeCustomFileManager(fileManagerId: FileManagerId) {
    managers.remove(fileManagerId)
  }

  fun getExternalFileManager(): ExternalFileManager {
    return managers[ExternalFile.FILE_MANAGER_ID] as? ExternalFileManager
      ?: throw IllegalStateException("ExternalFileManager is not added")
  }

  fun getRawFileManager(): RawFileManager {
    return managers[RawFile.FILE_MANAGER_ID] as? RawFileManager
      ?: throw IllegalStateException("RawFileManager is not added")
  }

  /**
   * Creates a raw file from a path.
   * Use this method to convert a java File by this path into an AbstractFile.
   * Does not create file on the disk automatically!
   * */
  fun fromPath(path: String): RawFile {
    return fromRawFile(File(path))
  }

  /**
   * Creates an external file from Uri.
   * Use this method to convert external file uri (file that may be located at sd card) into an
   * AbstractFile. Fails with [FsafException.NotFound] if it does not exist.
   * Does not create file on the disk automatically!
   * */
  @CheckResult
  fun fromUriOrError(uri: Uri): Result<ExternalFile> {
    // Everything (existence, type, name, ...) is loaded with a single query
    val documentFile = SAFHelper.queryDocumentOrError(appContext, uri)
      .getOrElse { error -> return Result.failure(error) }
      ?: return Result.failure(FsafException.NotFound(uri.toString()))

    if (!documentFile.isFile()) {
      return Result.success(externalFileManager.newExternalFile(Root.DirRoot(documentFile)))
    }

    val filename = documentFile.name()
      ?: return Result.failure(FsafException.Failed("The provider returned no name for $uri"))

    return Result.success(externalFileManager.newExternalFile(Root.FileRoot(documentFile, filename)))
  }

  @Deprecated("Use fromUriOrError()", ReplaceWith("fromUriOrError(uri).getOrNull()"))
  fun fromUri(uri: Uri): ExternalFile? = fromUriOrError(uri).getOrNull()

  /**
   * Creates RawFile from the Java File.
   * Use this method to convert a java File into an AbstractFile.
   * Does not create file on the disk automatically!
   * */
  fun fromRawFile(file: File): RawFile {
    if (file.isFile) {
      return RawFile(
        Root.FileRoot(file, file.name)
      )
    }

    return RawFile(
      Root.DirRoot(file)
    )
  }

  inline fun <reified T> registerBaseDir(baseDirectory: BaseDirectory) {
    registerBaseDir(T::class.java, baseDirectory)
  }

  fun registerBaseDir(clazz: Class<*>, baseDirectory: BaseDirectory) {
    directoryManager.registerBaseDir(clazz, baseDirectory)
  }

  inline fun <reified T> unregisterBaseDir() {
    unregisterBaseDir(T::class.java)
  }

  fun unregisterBaseDir(clazz: Class<*>) {
    directoryManager.unregisterBaseDir(clazz)
  }

  inline fun <reified T> newBaseDirectoryFileOrError(): Result<AbstractFile> {
    return newBaseDirectoryFileOrError(T::class.java)
  }

  @Deprecated("Use newBaseDirectoryFileOrError()", ReplaceWith("newBaseDirectoryFileOrError<T>().getOrNull()"))
  inline fun <reified T> newBaseDirectoryFile(): AbstractFile? {
    return newBaseDirectoryFileOrError(T::class.java).getOrNull()
  }

  inline fun <reified T> isBaseDirAlreadyRegistered(file: AbstractFile): Boolean {
    return isBaseDirAlreadyRegistered(T::class.java, file)
  }

  /**
   * [clazz] is a class of base directory we want to to update
   * */
  fun isBaseDirAlreadyRegistered(clazz: Class<*>, file: AbstractFile): Boolean {
    return directoryManager.isAlreadyRegistered(clazz, file)
  }

  inline fun <reified T> isBaseDirAlreadyRegistered(filePath: String): Boolean {
    return isBaseDirAlreadyRegistered(T::class.java, filePath)
  }

  /**
   * [clazz] is a class of base directory we want to to update
   * */
  fun isBaseDirAlreadyRegistered(clazz: Class<*>, filePath: String): Boolean {
    return directoryManager.isAlreadyRegistered(clazz, filePath)
  }

  inline fun <reified T> isBaseDirAlreadyRegistered(uri: Uri): Boolean {
    return isBaseDirAlreadyRegistered(T::class.java, uri)
  }

  /**
   * [clazz] is a class of base directory we want to to update
   * */
  fun isBaseDirAlreadyRegistered(clazz: Class<*>, uri: Uri): Boolean {
    return directoryManager.isAlreadyRegistered(clazz, uri)
  }

  /**
   * Instantiates a new AbstractFile with the root being in the base directory with [clazz]
   * base directory id. Fails if the base directory isn't registered, doesn't exist, isn't a
   * directory or the app lost its permission for it.
   *
   * Does not create file on the disk automatically! (just like the Java File)
   * Use one of the [createOrError] methods to create a file on the disk.
   * */
  @CheckResult
  fun newBaseDirectoryFileOrError(clazz: Class<*>): Result<AbstractFile> {
    val baseDir = directoryManager.getBaseDirByClass(clazz)
      ?: return Result.failure(FsafException.Failed("Base directory with class $clazz is not registered"))

    return when (baseDir.currentActiveBaseDirType()) {
      BaseDirectory.ActiveBaseDirType.SafBaseDir -> {
        val dirUri = checkNotNull(baseDir.getDirUri()) {
          "Current active base dir is SafBaseDir but baseDir.getDirUri() returned null! " +
            "If a base dir is active it must be not null!"
        }

        if (!SAFHelper.isTreeUri(baseDir)) {
          return Result.failure(FsafException.Failed("Not a tree uri ${baseDir.dirPath()}"))
        }

        if (!directoryManager.checkBaseDirSafStillHasPermissions(dirUri)) {
          return Result.failure(FsafException.NoPermission(dirUri.toString()))
        }

        // Existence, type and the virtual flag all come from this single query
        val treeDirectory = SAFHelper.queryDocumentOrError(appContext, dirUri)
          .getOrElse { error -> return Result.failure(error) }
          ?: return Result.failure(FsafException.NotFound(dirUri.toString()))

        if (!treeDirectory.isDirectory() || treeDirectory.isVirtual()) {
          return Result.failure(FsafException.NotADirectory(dirUri.toString()))
        }

        Result.success(externalFileManager.newExternalFile(Root.DirRoot(treeDirectory)))
      }
      BaseDirectory.ActiveBaseDirType.JavaFileBaseDir -> {
        val dirFile = checkNotNull(baseDir.getDirFile()) {
          "Current active base dir is JavaFileBaseDir but baseDir.getDirFile() returned null! " +
            "If a base dir is active it must be not null!"
        }

        when {
          !dirFile.exists() -> Result.failure(FsafException.NotFound(dirFile.absolutePath))
          !dirFile.isDirectory -> Result.failure(FsafException.NotADirectory(dirFile.absolutePath))
          else -> Result.success(RawFile(Root.DirRoot(dirFile)))
        }
      }
    }
  }

  @Deprecated("Use newBaseDirectoryFileOrError()", ReplaceWith("newBaseDirectoryFileOrError(clazz).getOrNull()"))
  fun newBaseDirectoryFile(clazz: Class<*>): AbstractFile? = newBaseDirectoryFileOrError(clazz).getOrNull()

  inline fun <reified T> baseDirectoryExists(): Boolean {
    return baseDirectoryExists(T::class.java)
  }

  /**
   * Checks whether at least one of the directory type exists for the current [BaseDirectory].
   * [BaseDirectory] may have a SAF directory and a fallback java file backed directory. If neither
   * of them is registered or they both don't exist this method returns false.
   * */
  fun baseDirectoryExists(clazz: Class<*>): Boolean {
    return newBaseDirectoryFileOrError(clazz).isSuccess
  }

  /**
   * Similar to [AbstractFile.cloneUnsafe]. Use only if you are sure in your input.
   * */
  @CheckResult
  fun createUnsafeOrError(baseDir: AbstractFile, path: String): Result<AbstractFile> {
    val segmentStrings = path.splitIntoSegments()

    val segments = segmentStrings.mapIndexed { index, segmentString ->
      if (index == segmentStrings.lastIndex && segmentString.extension() != null) {
        return@mapIndexed FileSegment(segmentString)
      }

      return@mapIndexed DirectorySegment(segmentString)
    }

    return createOrError(baseDir, segments)
  }

  /**
   * [name] should not contain an extension
   * */
  @CheckResult
  fun createDirOrError(baseDir: AbstractFile, name: String): Result<AbstractFile> {
    return createOrError(baseDir, DirectorySegment(name))
  }

  /**
   * [name] may contain an extension
   * */
  @CheckResult
  fun createFileOrError(baseDir: AbstractFile, name: String): Result<AbstractFile> {
    return createOrError(baseDir, FileSegment(name))
  }

  @CheckResult
  fun createOrError(baseDir: AbstractFile, segment: Segment): Result<AbstractFile> {
    return createOrError(baseDir, listOf(segment))
  }

  @CheckResult
  fun createOrError(baseDir: AbstractFile, vararg segments: Segment): Result<AbstractFile> {
    return createOrError(baseDir, segments.toList())
  }

  override fun createOrError(baseDir: AbstractFile, segments: List<Segment>): Result<AbstractFile> {
    if (segments.isEmpty() && exists(baseDir)) {
      return Result.success(baseDir)
    }

    // baseDir's own segments are created too
    return managerOf(baseDir).createOrError(baseDir.clone(), segments)
  }

  @Deprecated("Use createUnsafeOrError()", ReplaceWith("createUnsafeOrError(baseDir, path).getOrNull()"))
  fun createUnsafe(baseDir: AbstractFile, path: String): AbstractFile? =
    createUnsafeOrError(baseDir, path).getOrNullThrowingInvalidName()

  @Deprecated("Use createDirOrError()", ReplaceWith("createDirOrError(baseDir, name).getOrNull()"))
  fun createDir(baseDir: AbstractFile, name: String): AbstractFile? =
    createDirOrError(baseDir, name).getOrNullThrowingInvalidName()

  @Deprecated("Use createFileOrError()", ReplaceWith("createFileOrError(baseDir, name).getOrNull()"))
  fun createFile(baseDir: AbstractFile, name: String): AbstractFile? =
    createFileOrError(baseDir, name).getOrNullThrowingInvalidName()

  @Deprecated("Use createOrError()", ReplaceWith("createOrError(baseDir, segment).getOrNull()"))
  fun create(baseDir: AbstractFile, segment: Segment): AbstractFile? =
    createOrError(baseDir, segment).getOrNullThrowingInvalidName()

  @Deprecated("Use createOrError()", ReplaceWith("createOrError(baseDir, *segments).getOrNull()"))
  fun create(baseDir: AbstractFile, vararg segments: Segment): AbstractFile? =
    createOrError(baseDir, segments.toList()).getOrNullThrowingInvalidName()

  /**
   * Copies one file's contents into another. Does not, in any way, modify the source file
   * */
  @CheckResult
  fun copyFileContentsOrError(sourceFile: AbstractFile, destinationFile: AbstractFile): Result<Unit> {
    val inputStream = getInputStreamOrError(sourceFile)
      .getOrElse { error -> return Result.failure(error) }

    val outputStream = getOutputStreamOrError(destinationFile)
      .getOrElse { error ->
        inputStream.close()
        return Result.failure(error)
      }

    // close() is part of it: some providers only write the data when the stream is closed
    return fsafCatching(destinationFile.getFullPath()) {
      inputStream.use { outputStream.use { inputStream.copyInto(outputStream) } }
    }
  }

  @Deprecated(
    "Use copyFileContentsOrError()",
    ReplaceWith("copyFileContentsOrError(sourceFile, destinationFile).isSuccess")
  )
  fun copyFileContents(sourceFile: AbstractFile, destinationFile: AbstractFile): Boolean {
    return copyFileContentsOrError(sourceFile, destinationFile)
      .onFailure { error -> Log.e(TAG, "copyFileContents() failed", error) }
      .isSuccess
  }

  /**
   * [recursively] will copy [sourceDir]'s sub directories and files as well, if false then only the
   * files and directories directly inside [sourceDir] will be copied into the [destDir] (without
   * the contents of those directories).
   *
   * Existing files in [destDir] with the same names are overwritten, existing directories are
   * merged.
   *
   * [updateFunc] is a callback that has two parameters:
   * 1 - How many files and directories have been copied so far
   * 2 - Total amount of files and directories to be copied
   *
   * if [updateFunc] returns true that means that we need to cancel the copying (which still counts
   * as a success). If [updateFunc] is not provided then there is no way to cancel this method.
   *
   * Names the destination's provider wouldn't keep (see [fatFileNameAuthorities]) are handled by
   * [badPathSymbolResolutionStrategy]: replaced by default, with
   * [BadPathSymbolResolutionStrategy.ThrowAnException] the copy fails with
   * [FsafException.InvalidFileName] before anything is copied. Other failures stop the copy where it
   * is.
   * */
  @CheckResult
  fun copyDirectoryWithContentOrError(
    sourceDir: AbstractFile,
    destDir: AbstractFile,
    recursively: Boolean,
    // You may want to show some kind of a progress dialog which will show how many files have
    // been copied so far and how many are left
    updateFunc: ((Int, Int) -> Boolean)? = null
  ): Result<Unit> {
    for (dir in listOf(sourceDir, destDir)) {
      if (!exists(dir)) {
        return Result.failure(FsafException.NotFound(dir.getFullPath()))
      }

      if (!isDirectory(dir)) {
        return Result.failure(FsafException.NotADirectory(dir.getFullPath()))
      }
    }

    // Collect everything first (one listing per directory) so that the progress callback knows
    // the total. Relative paths are built from the names, never from uri/path strings, since the
    // same file may be represented by different strings.
    val entries = collectCopyEntriesOrError(sourceDir, recursively)
      .getOrElse { error -> return Result.failure(error) }

    if (entries.isEmpty()) {
      return Result.success(Unit)
    }

    val destRoot = flattenSegmentsOrError(destDir)
      .getOrElse { error -> return Result.failure(error) }
      ?: return Result.failure(FsafException.NotFound(destDir.getFullPath()))

    // Names the destination's provider wouldn't keep are rejected before anything is copied
    // (ThrowAnException only)
    val destExternalFileManager = managers[destRoot.getFileManagerId()] as? ExternalFileManager
    destExternalFileManager
      ?.invalidFileName(destRoot, entries.map { entry -> entry.relativePath.last() })
      ?.let { error -> return Result.failure(error) }

    // Destination directories by relative path. Directories created by this copy are known to be
    // empty, so their children can be created without checking whether they already exist.
    // Directories that already existed are listed once to find out what's already there.
    val destDirs = hashMapOf<List<String>, AbstractFile>(emptyList<String>() to destRoot)
    val freshDirs = hashSetOf<List<String>>()
    val existingNames = hashMapOf<List<String>, Set<String>>()

    for ((index, entry) in entries.withIndex()) {
      val parentPath = entry.relativePath.dropLast(1)
      val parentDir = checkNotNull(destDirs[parentPath]) {
        "copyDirectoryWithContent() parent of ${entry.relativePath} wasn't created"
      }

      // The name it gets in the destination (ReplaceBadSymbols), to compare with what's already there
      val name = destExternalFileManager?.providerName(parentDir, entry.relativePath.last())
        ?: entry.relativePath.last()
      val segment = if (entry.isDirectory) DirectorySegment(name) else FileSegment(name)

      val alreadyExists = parentPath !in freshDirs &&
        name in existingNames.getOrPut(parentPath) {
          namesInOrError(parentDir).getOrElse { error -> return Result.failure(error) }
        }

      val newFile = if (alreadyExists) {
        createOrError(parentDir, segment)
      } else {
        createNewOrError(parentDir, segment)
      }.getOrElse { error -> return Result.failure(error) }

      if (entry.isDirectory) {
        destDirs[entry.relativePath] = newFile
        if (!alreadyExists) {
          freshDirs += entry.relativePath
        }
      } else {
        copyFileContentsOrError(entry.file, newFile)
          .onFailure { error -> return Result.failure(error) }
      }

      val cancel = updateFunc?.invoke(index + 1, entries.size) ?: false
      if (cancel) {
        Log.d(TAG, "copyDirectoryWithContent() cancelled")
        return Result.success(Unit)
      }
    }

    return Result.success(Unit)
  }

  /**
   * @throws FsafException.InvalidFileName if the destination's provider wouldn't keep one of the
   * names
   * */
  @Deprecated(
    "Use copyDirectoryWithContentOrError()",
    ReplaceWith("copyDirectoryWithContentOrError(sourceDir, destDir, recursively, updateFunc).isSuccess")
  )
  fun copyDirectoryWithContent(
    sourceDir: AbstractFile,
    destDir: AbstractFile,
    recursively: Boolean,
    updateFunc: ((Int, Int) -> Boolean)? = null
  ): Boolean {
    return copyDirectoryWithContentOrError(sourceDir, destDir, recursively, updateFunc)
      .onFailure { error -> Log.e(TAG, "copyDirectoryWithContent() failed", error) }
      .getOrNullThrowingInvalidName() != null
  }

  private class CopyEntry(
    val file: AbstractFile,
    val relativePath: List<String>,
    val isDirectory: Boolean
  )

  /**
   * Breadth-first, so every directory comes before its contents.
   * */
  private fun collectCopyEntriesOrError(sourceDir: AbstractFile, recursively: Boolean): Result<List<CopyEntry>> {
    val entries = mutableListOf<CopyEntry>()
    val queue = LinkedList<Pair<AbstractFile, List<String>>>()
    queue.add(sourceDir to emptyList())

    while (queue.isNotEmpty()) {
      val (dir, dirPath) = queue.poll()!!

      val files = listFilesOrError(dir)
        .getOrElse { error -> return Result.failure(error) }

      for (file in files) {
        val name = getNameOrError(file)
          .getOrElse { error -> return Result.failure(error) }

        val isDirectory = isDirectory(file)
        val entry = CopyEntry(file, dirPath + name, isDirectory)
        entries += entry

        if (isDirectory && recursively) {
          queue.add(file to entry.relativePath)
        }
      }
    }

    return Result.success(entries)
  }

  private fun namesInOrError(dir: AbstractFile): Result<Set<String>> {
    val files = listFilesOrError(dir)
      .getOrElse { error -> return Result.failure(error) }

    return Result.success(files.mapNotNull { file -> getNameOrError(file).getOrNull() }.toSet())
  }

  /**
   * Creates [segment] directly inside [parentDir] without checking whether it already exists. Only
   * for directories that are known to be empty. Falls back to [createOrError] for custom file
   * managers.
   * */
  private fun createNewOrError(parentDir: AbstractFile, segment: Segment): Result<AbstractFile> {
    return when (val manager = managers[parentDir.getFileManagerId()]) {
      is ExternalFileManager -> manager.createNewOrError(parentDir, segment)
      is RawFileManager -> manager.createNewOrError(parentDir, segment)
      else -> createOrError(parentDir, segment)
    }
  }

  /**
   * Traverses the current directory (or also any sub-directory if [recursively] is true) and passes
   * files or directories (or both) into the [func] callback. Does not pass the directory where the
   * traversing has been started.
   *
   * [recursively] means that all of the subdirectories and their subdirectories will be traversed.
   * If false then only the [directory] dir's files will be traversed. If [traverseMode]
   * is [TraverseMode.OnlyFiles] and [recursively] is true then all the sub-directories will be
   * traversed but only the files will be passed into the callback
   * */
  fun traverseDirectory(
    directory: AbstractFile,
    recursively: Boolean,
    traverseMode: TraverseMode,
    func: (AbstractFile) -> Unit
  ) {
    if (!exists(directory)) {
      Log.e(TAG, "Source directory does not exists, path = ${directory.getFullPath()}")
      return
    }

    if (!isDirectory(directory)) {
      Log.e(TAG, "Source directory is not a directory, path = ${directory.getFullPath()}")
      return
    }

    if (!recursively) {
      listFilesOrError(directory).getOrDefault(emptyList()).forEach { file -> func(file) }
      return
    }

    val queue = LinkedList<AbstractFile>()
    queue.offer(directory)

    val directoryFullPath = directory.getFullPath()

    // Collect all of the inner files in the source directory
    while (queue.isNotEmpty()) {
      val file = queue.poll()
        ?: break

      when {
        isDirectory(file) -> {
          val innerFiles = listFilesOrError(file).getOrDefault(emptyList())
          if (traverseMode.includeDirs()) {
            if (file.getFullPath() != directoryFullPath) {
              func(file)
            }
          }

          innerFiles.forEach { innerFile ->
            queue.offer(innerFile)
          }
        }
        isFile(file) -> {
          if (traverseMode.includeFiles()) {
            if (file.getFullPath() != directoryFullPath) {
              func(file)
            }
          }
        }
        else -> Log.e(TAG, "file (${file.getFullPath()}) is neither a file nor a directory " +
          "(exists = ${exists(file)}")
      }
    }
  }

  override fun exists(file: AbstractFile): Boolean = managerOf(file).exists(file)

  override fun isFile(file: AbstractFile): Boolean = managerOf(file).isFile(file)

  override fun isDirectory(file: AbstractFile): Boolean = managerOf(file).isDirectory(file)

  override fun canRead(file: AbstractFile): Boolean = managerOf(file).canRead(file)

  override fun canWrite(file: AbstractFile): Boolean = managerOf(file).canWrite(file)

  override fun getSegmentNames(file: AbstractFile): List<String> = managerOf(file).getSegmentNames(file)

  override fun deleteOrError(file: AbstractFile): Result<Unit> = managerOf(file).deleteOrError(file)

  override fun deleteContentOrError(dir: AbstractFile): Result<Unit> = managerOf(dir).deleteContentOrError(dir)

  override fun getInputStreamOrError(file: AbstractFile): Result<InputStream> =
    managerOf(file).getInputStreamOrError(file)

  override fun getOutputStreamOrError(file: AbstractFile): Result<OutputStream> =
    managerOf(file).getOutputStreamOrError(file)

  override fun getNameOrError(file: AbstractFile): Result<String> = managerOf(file).getNameOrError(file)

  /**
   * @throws FsafException if the name can't be determined (e.g. the file doesn't exist)
   * */
  @Deprecated("Use getNameOrError()", ReplaceWith("getNameOrError(file).getOrNull()"))
  override fun getName(file: AbstractFile): String = getNameOrError(file).getOrThrow()

  override fun flattenSegmentsOrError(file: AbstractFile): Result<AbstractFile?> =
    managerOf(file).flattenSegmentsOrError(file)

  override fun findFileOrError(dir: AbstractFile, fileName: String): Result<AbstractFile?> =
    managerOf(dir).findFileOrError(dir, fileName)

  override fun getLength(file: AbstractFile): Long = managerOf(file).getLength(file)

  override fun listFilesOrError(dir: AbstractFile): Result<List<AbstractFile>> = managerOf(dir).listFilesOrError(dir)

  override fun lastModified(file: AbstractFile): Long = managerOf(file).lastModified(file)

  override fun getParcelFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode
  ): Result<ParcelFileDescriptor> = managerOf(file).getParcelFileDescriptorOrError(file, fileDescriptorMode)

  override fun <T> withFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode,
    func: (FileDescriptor) -> T
  ): Result<T> = managerOf(file).withFileDescriptorOrError(file, fileDescriptorMode, func)

  private fun managerOf(file: AbstractFile): BaseFileManager {
    return managers[file.getFileManagerId()]
      ?: throw NotImplementedError(
        "Not implemented for ${file.javaClass.name}, fileManagerId = ${file.getFileManagerId()}"
      )
  }

  /**
   * Manually creates a snapshot of a directory (with sub directories if [includeSubDirs] is true).
   * A SnapshotFileManager will be returned which uses the same interface as the other FileManagers.
   *
   * Snapshot is only created for ExternalFiles! RawFiles are not supported and snapshot won't be
   * created (RawFileManager will be returned instead). This method exists to make bulk
   * Storage Access Framework operations faster!
   *
   * Fails with [FsafException.NotFound]/[FsafException.NotADirectory] if [dir] isn't an existing
   * directory, or with whatever listing a directory failed with.
   *
   * @note: In case of RawFile the Java File API will be used (instead of creating a snapshot) which
   * is pretty fast by itself. So no snapshot will be created in case of RawFile.
   * */
  @CheckResult
  fun createSnapshotOrError(dir: AbstractFile, includeSubDirs: Boolean = false): Result<BaseFileManager> {
    if (!exists(dir)) {
      return Result.failure(FsafException.NotFound(dir.getFullPath()))
    }

    if (!isDirectory(dir)) {
      return Result.failure(FsafException.NotADirectory(dir.getFullPath()))
    }

    if (dir !is ExternalFile) {
      return Result.success(rawFileManager)
    }

    // A dir that still has segments (e.g. baseDir.clone("sub")) has to be resolved first,
    // otherwise its root would be snapshotted
    val snapshotRoot = flattenSegmentsOrError(dir)
      .getOrElse { error -> return Result.failure(error) }
      ?: return Result.failure(FsafException.NotFound(dir.getFullPath()))

    // The constructor lists the directories, a failure there is thrown as an FsafException
    return fsafCatching(dir.getFullPath()) {
      SnapshotFileManager(
        appContext,
        directoryManager,
        snapshotRoot.getFileRoot<CachingDocumentFile>().holder,
        includeSubDirs,
        badPathSymbolResolutionStrategy,
        pathBasedDocumentIdAuthorities,
        fatFileNameAuthorities
      )
    }
  }

  /**
   * @throws FsafException if the snapshot can't be created (see [createSnapshotOrError])
   * */
  @Deprecated("Use createSnapshotOrError()", ReplaceWith("createSnapshotOrError(dir, includeSubDirs).getOrThrow()"))
  fun createSnapshot(dir: AbstractFile, includeSubDirs: Boolean = false): BaseFileManager {
    return createSnapshotOrError(dir, includeSubDirs).getOrThrow()
  }

  /**
   * Returns true if a [file] is somewhere inside the [dir] directory. It may not be exactly inside
   * the [dir] but somewhere deeper (e.g. [dir] = /test, [file] = /test/1/2/3/4/file.txt will
   * return true).
   * Also returns false is both [dir] and [file] are directories with the same path
   * (basically if areTheSame(dir, file) == true)
   *
   * [dir] must be a directory! Will throw an IllegalArgumentException is a file is passed.
   * [file] may be a file or a directory.
   *
   * Does not check whether either of the input files exist!
   * */
  fun isChildOfDirectory(dir: AbstractFile, file: AbstractFile): Boolean {
    require(isDirectory(dir)) { "dir must be a directory!" }

    if (dir is RawFile && file is RawFile) {
      val dirSegments = dir.getFullPath().splitIntoSegments()
      val fileSegments = file.getFullPath().splitIntoSegments()

      return fileSegments.size > dirSegments.size &&
        fileSegments.subList(0, dirSegments.size) == dirSegments
    }

    if (dir is ExternalFile && file is ExternalFile) {
      val manager = managers[ExternalFile.FILE_MANAGER_ID] as? ExternalFileManager
        ?: return false

      return manager.isInside(dir, file)
    }

    // A raw file and a SAF document: only comparable on ExternalStorageProvider's storage volumes
    val dirLocation = storageLocationOf(dir)
      ?: return false
    val fileLocation = storageLocationOf(file)
      ?: return false

    return fileLocation.isInside(dirLocation)
  }

  /**
   * A handy method that returns true if the two [AbstractFile]s point to the same file or directory
   * even when they are backed by the different file API (e.g. file1 is a RawFile and file2 is an
   * ExternalFile).
   *
   * A raw file and a SAF document can only be the same when the document is ExternalStorageProvider's
   * and the raw file is on one of its storage volumes (primary storage or an SD card). Raw files in
   * internal storage (e.g. `Context.filesDir`) are never the same as a SAF document.
   *
   * Does not check whether either of the input files exist!
   * */
  fun areTheSame(file1: AbstractFile, file2: AbstractFile): Boolean {
    // Raw files: comparing the paths is enough. SAF files: only asks the provider when the document
    // ids alone can't tell (opaque ids and files with segments).
    if (file1 is RawFile && file2 is RawFile) {
      return file1.getFullPath() == file2.getFullPath()
    }

    if (file1 is ExternalFile && file2 is ExternalFile) {
      val manager = managers[ExternalFile.FILE_MANAGER_ID] as? ExternalFileManager
        ?: return file1 == file2

      return manager.isSameDocument(file1, file2)
    }

    val location1 = storageLocationOf(file1)
      ?: return false
    val location2 = storageLocationOf(file2)
      ?: return false

    return location1 == location2
  }

  /**
   * Location in ExternalStorageProvider terms of a raw file or an ExternalStorageProvider document,
   * null for anything else (e.g. internal storage, other providers).
   * */
  private fun storageLocationOf(file: AbstractFile): StorageLocation? {
    return when (file) {
      is RawFile -> StorageLocations.ofRawPath(file.getFullPath())
      is ExternalFile -> {
        val uri = file.getUri()
        if (uri.authority != StorageLocations.EXTERNAL_STORAGE_AUTHORITY) {
          return null
        }

        StorageLocations.ofExternalStorageDocument(SAFHelper.documentIdOf(uri))
      }
      else -> null
    }
  }

  companion object {
    private const val TAG = "FileManager"

    /**
     * Default for the pathBasedDocumentIdAuthorities parameter: providers whose document ids are
     * built from file paths ("primary:Download/dir/file.txt"), so a child's id can be built
     * directly instead of listing every directory on the way. Add yours with
     * `DEFAULT_PATH_BASED_DOCUMENT_ID_AUTHORITIES + "my.authority"`.
     * */
    @JvmField
    val DEFAULT_PATH_BASED_DOCUMENT_ID_AUTHORITIES: Set<String> = setOf(StorageLocations.EXTERNAL_STORAGE_AUTHORITY)

    /**
     * Default for the fatFileNameAuthorities parameter: providers that replace characters invalid on
     * FAT with '_' when creating a document ("a:b.txt" becomes "a_b.txt"). See
     * [BadPathSymbolResolutionStrategy] for how FSAF handles such names.
     * */
    @JvmField
    val DEFAULT_FAT_FILE_NAME_AUTHORITIES: Set<String> = setOf(StorageLocations.EXTERNAL_STORAGE_AUTHORITY)
  }
}