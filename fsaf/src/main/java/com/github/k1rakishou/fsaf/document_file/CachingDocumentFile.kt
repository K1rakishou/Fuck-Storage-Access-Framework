package com.github.k1rakishou.fsaf.document_file

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/**
 * A [DocumentFile] that remembers each value after reading it once. Thread-safe without locks:
 * values are only ever filled in, so two threads reading a value for the first time at the same
 * moment just both ask the provider and get the same answer.
 * */
open class CachingDocumentFile(
  protected val appContext: Context,
  val delegate: DocumentFile
) {
  @Volatile private var cachedExists: Boolean? = null
  @Volatile private var cachedIsFile: Boolean? = null
  @Volatile private var cachedIsDirectory: Boolean? = null
  @Volatile private var cachedIsVirtual: Boolean? = null
  @Volatile private var cachedCanRead: Boolean? = null
  @Volatile private var cachedCanWrite: Boolean? = null
  @Volatile private var cachedName: String? = null
  @Volatile private var cachedLen: Long? = null
  @Volatile private var cachedLastModified: Long? = null

  open fun exists(): Boolean = cachedExists ?: delegate.exists().also { cachedExists = it }

  open fun isFile(): Boolean = cachedIsFile ?: delegate.isFile.also { cachedIsFile = it }

  open fun isDirectory(): Boolean = cachedIsDirectory ?: delegate.isDirectory.also { cachedIsDirectory = it }

  open fun isVirtual(): Boolean = cachedIsVirtual ?: delegate.isVirtual.also { cachedIsVirtual = it }

  open fun canRead(): Boolean = cachedCanRead ?: delegate.canRead().also { cachedCanRead = it }

  open fun canWrite(): Boolean = cachedCanWrite ?: delegate.canWrite().also { cachedCanWrite = it }

  open fun name(): String? = cachedName ?: delegate.name.also { cachedName = it }

  open fun length(): Long = cachedLen ?: delegate.length().also { cachedLen = it }

  open fun lastModified(): Long = cachedLastModified ?: delegate.lastModified().also { cachedLastModified = it }

  open fun uri(): Uri {
    return delegate.uri
  }

  fun delete(): Boolean {
    val deleted = delegate.delete()
    if (deleted) {
      cachedExists = false
    }

    return deleted
  }
}
