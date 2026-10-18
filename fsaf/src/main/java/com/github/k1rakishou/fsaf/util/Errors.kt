package com.github.k1rakishou.fsaf.util

import com.github.k1rakishou.fsaf.FsafException
import java.io.FileNotFoundException

/**
 * Turns what a provider or file system call threw into an [FsafException]. Only meant for those
 * calls: FSAF's own argument checks (wrong use of the API) keep throwing.
 * */
internal fun Throwable.toFsafException(path: String): FsafException {
  return when (this) {
    is FsafException -> this
    is FileNotFoundException -> FsafException.NotFound(path, this)
    is SecurityException -> FsafException.NoPermission(path, this)
    // Several providers (e.g. ExternalStorageProvider) report unknown documents this way
    is IllegalArgumentException -> FsafException.NotFound(path, this)
    else -> FsafException.Failed("$path: ${message ?: javaClass.simpleName}", this)
  }
}

/** Runs a provider or file system call, any exception becomes a failure (see [toFsafException]) */
internal inline fun <T> fsafCatching(path: String, block: () -> T): Result<T> {
  return try {
    Result.success(block())
  } catch (error: Exception) {
    Result.failure(error.toFsafException(path))
  }
}

/** For the deprecated nullable API: null on failure, except for invalid names which were thrown */
internal fun <T> Result<T>.getOrNullThrowingInvalidName(): T? {
  return getOrElse { error ->
    if (error is FsafException.InvalidFileName) {
      throw error
    }

    null
  }
}
