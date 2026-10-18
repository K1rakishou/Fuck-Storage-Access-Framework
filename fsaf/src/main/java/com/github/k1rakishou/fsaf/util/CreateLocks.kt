package com.github.k1rakishou.fsaf.util

/**
 * Serializes "find or create" of the same child in the same directory, so that two threads creating
 * the same path don't both decide it's missing and both create it (SAF providers then make a
 * "name (1)" duplicate instead of failing). Process-wide, so separate FileManager instances are
 * covered too. Striped: unrelated creations only contend on a hash collision.
 *
 * [parentKey] must identify the parent directory itself (e.g. authority + document id), not one
 * of its uris.
 * */
internal object CreateLocks {
  private const val STRIPES = 256
  private val locks = Array(STRIPES) { Any() }

  fun <T> withLock(parentKey: String, childName: String, block: () -> T): T {
    // Lowercase: on case-insensitive storages "A" and "a" are the same child
    val hash = (parentKey + '/' + childName.lowercase()).hashCode()
    return synchronized(locks[Math.floorMod(hash, STRIPES)]) { block() }
  }
}
