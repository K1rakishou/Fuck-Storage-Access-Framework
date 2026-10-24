package com.github.k1rakishou.fsaf.manager

import android.os.ParcelFileDescriptor
import androidx.annotation.CheckResult
import com.github.k1rakishou.fsaf.FsafException
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.FileDescriptorMode
import com.github.k1rakishou.fsaf.file.Segment
import com.github.k1rakishou.fsaf.util.getOrNullThrowingInvalidName
import java.io.FileDescriptor
import java.io.InputStream
import java.io.OutputStream

/**
 * Operations that can fail for a reason outside of the app's control (the file is missing, the
 * permission was revoked, the provider refused, ...) return a [Result] whose failure is an
 * [FsafException] (`...OrError()` functions). Plain queries ([exists], [isFile], [getLength], ...)
 * return their value directly.
 *
 * The old nullable/Boolean functions are deprecated wrappers around the `...OrError()` ones.
 * Implementations only implement the `...OrError()` functions.
 * */
interface BaseFileManager {

  /** Creates [baseDir] itself (including its own segments) */
  @CheckResult
  fun createOrError(baseDir: AbstractFile): Result<AbstractFile> = createOrError(baseDir, emptyList())

  /**
   * Creates a new file that consists of the root directory and segments (sub dirs or the file name)
   * Behaves similarly to Java's mkdirs() method but work not only with directories but files as well.
   * Existing files and directories are reused.
   *
   * Fails with [FsafException.InvalidFileName] for SAF files when the provider would create one of
   * the names under a different name (see FileManager's fatFileNameAuthorities) and the strategy is
   * [com.github.k1rakishou.fsaf.BadPathSymbolResolutionStrategy.ThrowAnException], with
   * [FsafException.NotADirectory] when something on the way is a file, and with
   * [FsafException.NotAFile]/[FsafException.NotADirectory] when the last segment already exists as
   * the other type.
   * */
  @CheckResult
  fun createOrError(baseDir: AbstractFile, segments: List<Segment>): Result<AbstractFile>

  /**
   * Check whether a file or a directory exists
   * */
  fun exists(file: AbstractFile): Boolean

  /**
   * Check whether this AbstractFile is actually a file on the disk
   * */
  fun isFile(file: AbstractFile): Boolean

  /**
   * Check whether this AbstractFile is actually a directory
   * */
  fun isDirectory(file: AbstractFile): Boolean

  /**
   * Check whether it is possible to read from this file (or whether a directory has a read
   * permission)
   * */
  fun canRead(file: AbstractFile): Boolean

  /**
   * Check whether it is possible to write into this file (or whether a directory has a write
   * permission)
   * */
  fun canWrite(file: AbstractFile): Boolean

  /**
   * Converts full file/directory path into a list of path segments ("/1/2/3" -> ["1", "2", "3"])
   * */
  fun getSegmentNames(file: AbstractFile): List<String>

  /**
   * Deletes this file or directory (with everything inside it). Succeeds if it doesn't exist.
   * */
  @CheckResult
  fun deleteOrError(file: AbstractFile): Result<Unit>

  /**
   * Deletes the contents of this directory. Stops at the first failure, so some files may already
   * be deleted then.
   * */
  @CheckResult
  fun deleteContentOrError(dir: AbstractFile): Result<Unit>

  /**
   * Opens an input stream of this file
   * */
  @CheckResult
  fun getInputStreamOrError(file: AbstractFile): Result<InputStream>

  /**
   * Opens an output stream of this file, its old content is discarded
   * */
  @CheckResult
  fun getOutputStreamOrError(file: AbstractFile): Result<OutputStream>

  /**
   * Returns the name of this file or directory. Succeeds without looking at the file when the name
   * is already known (raw files, like java.io.File.getName(), or a file name as the last segment),
   * otherwise fails with [FsafException.NotFound] if it doesn't exist.
   * */
  @CheckResult
  fun getNameOrError(file: AbstractFile): Result<String>

  /**
   * AbstractFile may contain multiple segments internally (e.g. a file that is deep inside the
   * directory structure). When using a file with multiple segments with such operators like
   * [getLength], [canRead], [canWrite], [getNameOrError] etc, the file has to be looked up first,
   * every time. To avoid that, get rid of those segments with [flattenSegmentsOrError]: it looks the
   * file up once and returns a file without segments. Succeeds with null if the file doesn't exist.
   * */
  @CheckResult
  fun flattenSegmentsOrError(file: AbstractFile): Result<AbstractFile?>

  /**
   * Searches for a file with name [fileName] inside this directory. Succeeds with null if there is
   * none (or [dir] is a file).
   * */
  @CheckResult
  fun findFileOrError(dir: AbstractFile, fileName: String): Result<AbstractFile?>

  /**
   * Returns the length of this file
   * */
  fun getLength(file: AbstractFile): Long

  /**
   * Returns all files and directories inside this directory, directories first. Empty for a file
   * (like java.io.File), fails with [FsafException.NotFound] if [dir] doesn't exist.
   * */
  @CheckResult
  fun listFilesOrError(dir: AbstractFile): Result<List<AbstractFile>>

  /**
   * Returns lastModified parameters of this file or directory
   * */
  fun lastModified(file: AbstractFile): Long

  @CheckResult
  fun getParcelFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode
  ): Result<ParcelFileDescriptor>

  /**
   * Useful method to safely work this this file's fileDescriptor (it is automatically closed upon
   * exiting the callback). Exceptions thrown by [func] are not caught.
   * */
  fun <T> withFileDescriptorOrError(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode,
    func: (FileDescriptor) -> T
  ): Result<T>

  // Deprecated nullable/Boolean API, kept for one major version

  @Deprecated("Use createOrError()", ReplaceWith("createOrError(baseDir).getOrNull()"))
  fun create(baseDir: AbstractFile): AbstractFile? =
    createOrError(baseDir).getOrNullThrowingInvalidName()

  /**
   * @throws FsafException.InvalidFileName when the provider would change one of the names
   * */
  @Deprecated("Use createOrError()", ReplaceWith("createOrError(baseDir, segments).getOrNull()"))
  fun create(baseDir: AbstractFile, segments: List<Segment>): AbstractFile? =
    createOrError(baseDir, segments).getOrNullThrowingInvalidName()

  @Deprecated("Use deleteOrError()", ReplaceWith("deleteOrError(file).isSuccess"))
  fun delete(file: AbstractFile): Boolean = deleteOrError(file).isSuccess

  @Deprecated("Use deleteContentOrError()", ReplaceWith("deleteContentOrError(dir).isSuccess"))
  fun deleteContent(dir: AbstractFile): Boolean = deleteContentOrError(dir).isSuccess

  @Deprecated("Use getInputStreamOrError()", ReplaceWith("getInputStreamOrError(file).getOrNull()"))
  fun getInputStream(file: AbstractFile): InputStream? = getInputStreamOrError(file).getOrNull()

  @Deprecated("Use getOutputStreamOrError()", ReplaceWith("getOutputStreamOrError(file).getOrNull()"))
  fun getOutputStream(file: AbstractFile): OutputStream? = getOutputStreamOrError(file).getOrNull()

  @Deprecated("Use getNameOrError()", ReplaceWith("getNameOrError(file).getOrNull()"))
  fun getName(file: AbstractFile): String? = getNameOrError(file).getOrNull()

  @Deprecated("Use flattenSegmentsOrError()", ReplaceWith("flattenSegmentsOrError(file).getOrNull()"))
  fun flattenSegments(file: AbstractFile): AbstractFile? = flattenSegmentsOrError(file).getOrNull()

  @Deprecated("Use findFileOrError()", ReplaceWith("findFileOrError(dir, fileName).getOrNull()"))
  fun findFile(dir: AbstractFile, fileName: String): AbstractFile? =
    findFileOrError(dir, fileName).getOrNull()

  @Deprecated("Use listFilesOrError()", ReplaceWith("listFilesOrError(dir).getOrDefault(emptyList())"))
  fun listFiles(dir: AbstractFile): List<AbstractFile> = listFilesOrError(dir).getOrDefault(emptyList())

  @Deprecated(
    "Use getParcelFileDescriptorOrError()",
    ReplaceWith("getParcelFileDescriptorOrError(file, fileDescriptorMode).getOrNull()")
  )
  fun getParcelFileDescriptor(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode
  ): ParcelFileDescriptor? = getParcelFileDescriptorOrError(file, fileDescriptorMode).getOrNull()

  @Deprecated(
    "Use withFileDescriptorOrError()",
    ReplaceWith("withFileDescriptorOrError(file, fileDescriptorMode, func).getOrNull()")
  )
  fun <T> withFileDescriptor(
    file: AbstractFile,
    fileDescriptorMode: FileDescriptorMode,
    func: (FileDescriptor) -> T?
  ): T? = withFileDescriptorOrError(file, fileDescriptorMode, func).getOrNull()
}
