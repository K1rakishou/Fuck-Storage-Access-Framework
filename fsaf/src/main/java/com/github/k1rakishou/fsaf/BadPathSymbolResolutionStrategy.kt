package com.github.k1rakishou.fsaf

/**
 * What to do with names that contain characters invalid on FAT (`" * / : < > ? \ |` and control
 * characters) in directories of providers that replace them with '_' when creating a document (see
 * FileManager's fatFileNameAuthorities, by default ExternalStorageProvider). Such a provider
 * creates "a:b.txt" as "a_b.txt", so without any handling the file is created under a different
 * name and every later lookup of "a:b.txt" fails.
 *
 * Names in other providers' directories and raw files are always used as given.
 * */
enum class BadPathSymbolResolutionStrategy {
  /**
   * Good for debug/dev builds. Creating a file or directory with such a name fails with
   * [FsafException.InvalidFileName] (the deprecated nullable functions throw it) before anything is
   * created. Lookups of such names just don't find anything.
   * */
  ThrowAnException,

  /**
   * Good for release builds, and the default. Every invalid character is replaced with '_' the
   * same way the provider does it, both when creating and when looking files up. So
   * `create(dir, "a:b.txt")` creates "a_b.txt", and `dir.clone(FileSegment("a:b.txt"))` refers to
   * that same file (its name, uri and equality are the ones of "a_b.txt").
   * */
  ReplaceBadSymbols,

  /**
   * Names are passed to the provider as given. The provider still replaces the characters when
   * creating a document, so lookups by the original name won't find what was created.
   * */
  Ignore
}
