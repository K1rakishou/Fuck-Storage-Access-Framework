package com.github.k1rakishou.fsaf

/**
 * Thrown by `create()` (and `copyDirectoryWithContent()`) when the provider wouldn't keep
 * [fileName] as it is. ExternalStorageProvider, for example, silently replaces characters that are
 * invalid on FAT (`" * : < > ? \ |` and control characters) with '_', so the file would be created
 * under a different name and could never be found by the one that was asked for. Nothing is
 * created when this is thrown.
 * */
class InvalidFileNameException(
  val fileName: String,
  message: String
) : IllegalArgumentException(message)
