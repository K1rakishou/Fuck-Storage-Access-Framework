package com.github.k1rakishou.fsaf.provider

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * Test-side handle for a [FileBackedDocumentsProvider] that runs in another process.
 * */
class ProviderControl(
  private val authority: String,
  providerClass: Class<out FileBackedDocumentsProvider>
) {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext

  /** Same directory the provider uses (both processes share the app's files dir). */
  val rootDir: File = FileBackedDocumentsProvider.rootDirFor(context.filesDir, providerClass)

  /** Deletes all files and forgets all document ids, resets the stats. */
  fun reset() {
    call(FileBackedDocumentsProvider.METHOD_RESET)
  }

  fun stats(): FileBackedDocumentsProvider.Stats {
    return FileBackedDocumentsProvider.statsFromBundle(call(FileBackedDocumentsProvider.METHOD_GET_STATS))
  }

  fun resetStats() {
    call(FileBackedDocumentsProvider.METHOD_RESET_STATS)
  }

  /** Every child listing sleeps for [delayMs] (0 to turn it off) */
  fun setListingDelay(delayMs: Long) {
    call(FileBackedDocumentsProvider.METHOD_SET_LISTING_DELAY, delayMs.toString())
  }

  /** Write opens throw a SecurityException, see [FileBackedDocumentsProvider] */
  fun setReadOnly(readOnly: Boolean) {
    call(FileBackedDocumentsProvider.METHOD_SET_READ_ONLY, readOnly.toString())
  }

  /** Whether the provider supports findDocumentPath(), see [FileBackedDocumentsProvider] */
  fun setFindPathSupported(supported: Boolean) {
    call(FileBackedDocumentsProvider.METHOD_SET_FIND_PATH_SUPPORTED, supported.toString())
  }

  private fun call(method: String, arg: String? = null) = checkNotNull(context.contentResolver.call(authority, method, arg, null)) {
    "Provider $authority returned null for $method"
  }

  companion object {
    val pathIds = ProviderControl(PathIdDocumentsProvider.AUTHORITY, PathIdDocumentsProvider::class.java)
    val opaqueIds = ProviderControl(OpaqueIdDocumentsProvider.AUTHORITY, OpaqueIdDocumentsProvider::class.java)
  }
}
