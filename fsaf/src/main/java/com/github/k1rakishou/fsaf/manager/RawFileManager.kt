package com.github.k1rakishou.fsaf.manager

import android.os.ParcelFileDescriptor
import com.github.k1rakishou.fsaf.FsafException
import com.github.k1rakishou.fsaf.extensions.appendMany
import com.github.k1rakishou.fsaf.extensions.extension
import com.github.k1rakishou.fsaf.file.*
import com.github.k1rakishou.fsaf.util.FSAFUtils
import com.github.k1rakishou.fsaf.util.fsafCatching
import java.io.*

/**
 * Provides an API to work with regular Java files
 * */
class RawFileManager : BaseFileManager {

  override fun createOrError(baseDir: AbstractFile): Result<RawFile> {
    return createOrError(baseDir, emptyList())
  }

  /**
   * Creates [baseDir] (including its own segments) with [segments] appended to it.
   * */
  override fun createOrError(baseDir: AbstractFile, segments: List<Segment>): Result<RawFile> {
    val root = baseDir.getFileRoot<File>()
    val allSegments = baseDir.getFileSegments() + segments

    if (allSegments.isEmpty()) {
      return createRoot(baseDir as RawFile)
    }

    if (root is Root.FileRoot) {
      return Result.failure(FsafException.NotADirectory(root.holder.absolutePath))
    }

    var newFile = root.holder
    for ((index, segment) in allSegments.withIndex()) {
      newFile = File(newFile, segment.name)
      val isLast = index == allSegments.lastIndex

      val created = fsafCatching(newFile.absolutePath) {
        // createNewFile()/mkdir() return false when another thread created it in the meantime,
        // which is fine as long as it's there now
        if (segment.isFileName) newFile.createNewFile() else newFile.mkdir()
      }.getOrElse { error -> return Result.failure(error) }

      if (!created && !newFile.exists()) {
        return Result.failure(FsafException.Failed("Couldn't create ${newFile.absolutePath}"))
      }

      if (!isLast && !newFile.isDirectory) {
        return Result.failure(FsafException.NotADirectory(newFile.absolutePath))
      }

      if (isLast && segment.isFileName && !newFile.isFile) {
        return Result.failure(FsafException.NotAFile(newFile.absolutePath))
      }

      if (isLast && !segment.isFileName && !newFile.isDirectory) {
        return Result.failure(FsafException.NotADirectory(newFile.absolutePath))
      }
    }

    val lastSegment = allSegments.last()
    val newRoot = if (lastSegment.isFileName) {
      Root.FileRoot(newFile, lastSegment.name)
    } else {
      Root.DirRoot(newFile)
    }

    return Result.success(RawFile(newRoot))
  }

  /** Creates a root without segments: a file if its name has an extension, a directory otherwise */
  private fun createRoot(baseDir: RawFile): Result<RawFile> {
    val rootFile = baseDir.getFileRoot<File>().holder
    if (rootFile.exists()) {
      return Result.success(baseDir)
    }

    // Hacky but there is no other way since there are no segments
    val created = fsafCatching(rootFile.absolutePath) {
      if (rootFile.name.extension() != null) rootFile.createNewFile() else rootFile.mkdirs()
    }.getOrElse { error -> return Result.failure(error) }

    if (!created && !rootFile.exists()) {
      return Result.failure(FsafException.Failed("Couldn't create ${rootFile.absolutePath}"))
    }

    return Result.success(baseDir)
  }

  /**
   * Creates [segment] directly inside [parentDir] (which must not have segments). Same as
   * [createOrError] for raw files (checking costs nothing there), exists for symmetry with
   * [ExternalFileManager.createNewOrError].
   * */
  internal fun createNewOrError(parentDir: AbstractFile, segment: Segment): Result<RawFile> {
    check(parentDir.getFileSegments().isEmpty()) { "createNew() parentDir must not have segments" }
    return createOrError(parentDir, listOf(segment))
  }

  override fun exists(file: AbstractFile): Boolean =
    toFile(file.clone()).exists()

  override fun isFile(file: AbstractFile): Boolean =
    toFile(file.clone()).isFile

  override fun isDirectory(file: AbstractFile): Boolean =
    toFile(file.clone()).isDirectory

  override fun canRead(file: AbstractFile): Boolean =
    toFile(file.clone()).canRead()

  override fun canWrite(file: AbstractFile): Boolean =
    toFile(file.clone()).canWrite()

  override fun getSegmentNames(file: AbstractFile): List<String> {
    return file.getFullPath()
      .split(File.separatorChar)
  }

  override fun deleteOrError(file: AbstractFile): Result<Unit> {
    val javaFile = toFile(file.clone())
    if (!javaFile.exists()) {
      return Result.success(Unit)
    }

    val deleted = fsafCatching(javaFile.absolutePath) {
      if (javaFile.isFile) javaFile.delete() else FSAFUtils.deleteDirectory(javaFile, true)
    }.getOrElse { error -> return Result.failure(error) }

    if (!deleted) {
      return Result.failure(FsafException.Failed("Couldn't delete ${javaFile.absolutePath}"))
    }

    return Result.success(Unit)
  }

  override fun deleteContentOrError(dir: AbstractFile): Result<Unit> {
    val directory = toFile(dir.clone())
    if (!directory.exists()) {
      return Result.failure(FsafException.NotFound(directory.absolutePath))
    }

    if (!directory.isDirectory) {
      return Result.failure(FsafException.NotADirectory(directory.absolutePath))
    }

    val deleted = fsafCatching(directory.absolutePath) { FSAFUtils.deleteDirectory(directory, false) }
      .getOrElse { error -> return Result.failure(error) }

    if (!deleted) {
      return Result.failure(FsafException.Failed("Couldn't delete the contents of ${directory.absolutePath}"))
    }

    return Result.success(Unit)
  }

  override fun getInputStreamOrError(file: AbstractFile): Result<InputStream> {
    val javaFile = existingFileOrError(file, needsWrite = false)
      .getOrElse { error -> return Result.failure(error) }

    return fsafCatching(javaFile.absolutePath) { javaFile.inputStream() }
  }

  override fun getOutputStreamOrError(file: AbstractFile): Result<OutputStream> {
    val javaFile = existingFileOrError(file, needsWrite = true)
      .getOrElse { error -> return Result.failure(error) }

    return fsafCatching(javaFile.absolutePath) { javaFile.outputStream() }
  }

  override fun getNameOrError(file: AbstractFile): Result<String> {
    return Result.success(toFile(file.clone()).name)
  }

  override fun flattenSegmentsOrError(file: AbstractFile): Result<AbstractFile?> {
    val resultFile = File(file.getFullPath())
    if (!resultFile.exists()) {
      return Result.success(null)
    }

    return Result.success(toRawFile(resultFile))
  }

  override fun findFileOrError(dir: AbstractFile, fileName: String): Result<AbstractFile?> {
    if (dir.isFileHandle()) {
      // Like java.io.File: a file has no children
      return Result.success(null)
    }

    val resultFile = File(toFile(dir.clone()), fileName)
    if (!resultFile.exists()) {
      return Result.success(null)
    }

    return Result.success(toRawFile(resultFile))
  }

  override fun getLength(file: AbstractFile): Long = toFile(file.clone()).length()

  override fun lastModified(file: AbstractFile): Long {
    return toFile(file.clone()).lastModified()
  }

  override fun listFilesOrError(dir: AbstractFile): Result<List<AbstractFile>> {
    if (dir.isFileHandle()) {
      // Like java.io.File: a file has no children
      return Result.success(emptyList())
    }

    val directory = toFile(dir.clone())
    if (!directory.exists()) {
      return Result.failure(FsafException.NotFound(directory.absolutePath))
    }

    if (!directory.isDirectory) {
      return Result.success(emptyList())
    }

    val files = directory.listFiles()
      // An existing directory that can't be listed
      ?: return Result.failure(FsafException.NoPermission(directory.absolutePath))

    // Directories first. Partitioned rather than sorted: one isDirectory (a syscall) per file.
    val (directories, regularFiles) = files.partition { file -> file.isDirectory }
    return Result.success(
      directories.map { file -> RawFile(Root.DirRoot(file)) } +
        regularFiles.map { file -> RawFile(Root.FileRoot(file, file.name)) }
    )
  }

  override fun getParcelFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode
  ): Result<ParcelFileDescriptor> {
    val javaFile = existingFileOrError(file, needsWrite = fileDescriptorMode != FileDescriptorMode.Read)
      .getOrElse { error -> return Result.failure(error) }

    return fsafCatching(javaFile.absolutePath) {
      ParcelFileDescriptor.open(javaFile, ParcelFileDescriptor.parseMode(fileDescriptorMode.mode))
    }
  }

  override fun <T> withFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode,
    func: (FileDescriptor) -> T
  ): Result<T> {
    val javaFile = existingFileOrError(file, needsWrite = fileDescriptorMode != FileDescriptorMode.Read)
      .getOrElse { error -> return Result.failure(error) }

    val stream = fsafCatching(javaFile.absolutePath) {
      when (fileDescriptorMode) {
        FileDescriptorMode.Read -> FileInputStream(javaFile)
        FileDescriptorMode.Write,
        FileDescriptorMode.WriteTruncate -> FileOutputStream(javaFile, false)
      }
    }.getOrElse { error -> return Result.failure(error) }

    // Exceptions thrown by func are the caller's
    return Result.success(
      stream.use {
        when (stream) {
          is FileInputStream -> func(stream.fd)
          is FileOutputStream -> func(stream.fd)
          else -> error("Unexpected stream $stream")
        }
      }
    )
  }

  /** [file] as a java File if it exists, is a file and can be read (or written) */
  private fun existingFileOrError(file: AbstractFile, needsWrite: Boolean): Result<File> {
    val javaFile = toFile(file.clone())

    return when {
      !javaFile.exists() -> Result.failure(FsafException.NotFound(javaFile.absolutePath))
      !javaFile.isFile -> Result.failure(FsafException.NotAFile(javaFile.absolutePath))
      needsWrite && !javaFile.canWrite() -> Result.failure(FsafException.NoPermission(javaFile.absolutePath))
      !needsWrite && !javaFile.canRead() -> Result.failure(FsafException.NoPermission(javaFile.absolutePath))
      else -> Result.success(javaFile)
    }
  }

  private fun toRawFile(file: File): RawFile {
    return if (file.isFile) RawFile(Root.FileRoot(file, file.name)) else RawFile(Root.DirRoot(file))
  }

  private fun toFile(file: AbstractFile): File {
    val root = file.getFileRoot<File>()
    val segments = file.getFileSegments()

    return if (segments.isEmpty()) {
      root.holder
    } else {
      root.holder.appendMany(segments.map { segment -> segment.name })
    }
  }
}
