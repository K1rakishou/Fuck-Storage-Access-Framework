package com.github.k1rakishou.fsaf

/**
 * Why an operation failed. Returned (never thrown) by the `...OrError()` functions of
 * [com.github.k1rakishou.fsaf.manager.BaseFileManager] and [FileManager] as the failure of a
 * [Result]. The original exception, if there was one, is the [cause].
 * */
sealed class FsafException(message: String, cause: Throwable? = null) : Exception(message, cause) {

  /** The file or directory doesn't exist (or a directory on the way to it doesn't) */
  class NotFound(val path: String, cause: Throwable? = null) :
    FsafException("Not found: $path", cause)

  /** The app has no (or no longer any) permission to access it */
  class NoPermission(val path: String, cause: Throwable? = null) :
    FsafException("No permission: $path", cause)

  /**
   * The provider wouldn't keep [fileName] as it is. ExternalStorageProvider, for example, silently
   * replaces characters that are invalid on FAT (`" * : < > ? \ |` and control characters) with '_',
   * so the file would be created under a different name. Nothing is created when this is returned.
   * */
  class InvalidFileName(val fileName: String, message: String) : FsafException(message)

  /** A directory was needed (e.g. to list it or to create something inside it) but it's a file */
  class NotADirectory(val path: String) : FsafException("Not a directory: $path")

  /** A file was needed (e.g. to open a stream) but it's a directory */
  class NotAFile(val path: String) : FsafException("Not a file: $path")

  /** Anything else: the provider refused or returned nothing, an I/O error, ... */
  class Failed(message: String, cause: Throwable? = null) : FsafException(message, cause)
}
