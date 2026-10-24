package com.github.k1rakishou.fsaf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf.file.Segment
import com.github.k1rakishou.fsaf.provider.FileBackedDocumentsProvider
import com.github.k1rakishou.fsaf.provider.OpaqueIdDocumentsProvider
import com.github.k1rakishou.fsaf.provider.ProviderControl
import com.github.k1rakishou.fsaf.provider.PathIdDocumentsProvider
import java.io.File

/**
 * Which storage implementation a test runs against. Tests are parameterized over this so every
 * backend has to behave the same way.
 * */
enum class Backend(val isSaf: Boolean) {
  /** SAF, ExternalStorageProvider-like document ids ("root:a/b/c") */
  SafPathIds(true),

  /** SAF, opaque document ids (like Downloads/cloud providers) */
  SafOpaqueIds(true),

  /** Plain java.io.File */
  RawFiles(false);

  val authority: String
    get() = when (this) {
      SafPathIds -> PathIdDocumentsProvider.AUTHORITY
      SafOpaqueIds -> OpaqueIdDocumentsProvider.AUTHORITY
      RawFiles -> throw IllegalStateException("RawFiles has no authority")
    }

  /**
   * Document id of the directory the test tree uri points at. For path ids this is a sub
   * directory ("root:base"), like a user picking "primary:Download" in the system picker, which is
   * the common case. [VolumeRootTreeTest] covers a tree at the volume root.
   * */
  val treeDocId: String
    get() = when (this) {
      SafPathIds -> PathIdDocumentsProvider.ROOT_DOC_ID + TestEnvironment.BASE_DIR_NAME
      SafOpaqueIds -> OpaqueIdDocumentsProvider.ROOT_DOC_ID
      RawFiles -> throw IllegalStateException("RawFiles has no document ids")
    }

  /** Relative path of the tree directory inside the provider's root directory. */
  val treeRelativePath: String
    get() = if (this == SafPathIds) TestEnvironment.BASE_DIR_NAME else ""

  val provider: ProviderControl?
    get() = when (this) {
      SafPathIds -> ProviderControl.pathIds
      SafOpaqueIds -> ProviderControl.opaqueIds
      RawFiles -> null
    }
}

/**
 * Sets up an empty base directory for a [Backend] and a fresh [FileManager].
 * */
class TestEnvironment(
  val backend: Backend,
  strategy: BadPathSymbolResolutionStrategy = BadPathSymbolResolutionStrategy.ReplaceBadSymbols
) {
  val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
  val fileManager = newFileManager(strategy)

  /** Backing directory on disk, for asserting what actually happened. */
  val rootDir: File

  /** The base directory as an [AbstractFile], empty at the start of every test. */
  val baseDir: AbstractFile

  init {
    if (backend.isSaf) {
      val provider = backend.provider!!
      provider.reset()
      rootDir = File(provider.rootDir, backend.treeRelativePath)
      rootDir.mkdirs()

      // A real app gets this grant from the ACTION_OPEN_DOCUMENT_TREE picker. The provider is
      // protected by MANAGE_DOCUMENTS, so without a grant even its own app fails
      // checkCallingOrSelfUriPermission() and FSAF's canRead()/canWrite() return false.
      context.grantUriPermission(
        context.packageName,
        treeUri(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
          Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
          Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
      )

      baseDir = fileManager.fromUriOrError(treeUri()).getOrThrow()
    } else {
      rootDir = File(context.filesDir, "raw_backend")
      rootDir.deleteRecursively()
      check(rootDir.mkdirs()) { "Couldn't create $rootDir" }

      baseDir = fileManager.fromRawFile(rootDir)
    }

    // Setup above may have hit the provider; tests only care about what they do themselves.
    resetStats()
  }

  fun treeUri(): Uri = DocumentsContract.buildTreeDocumentUri(backend.authority, backend.treeDocId)

  /** Takes away the write grant on the test tree, leaving read access (SAF backends only). */
  fun revokeWritePermission() {
    // The grant alone isn't enforced on the providers (same uid), see FileBackedDocumentsProvider
    backend.provider!!.setReadOnly(true)

    context.revokeUriPermission(treeUri(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    context.grantUriPermission(
      context.packageName,
      treeUri(),
      Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    )
  }

  fun stats(): FileBackedDocumentsProvider.Stats = checkNotNull(backend.provider) {
    "Backend $backend has no provider stats"
  }.stats()

  fun resetStats() {
    backend.provider?.resetStats()
  }

  /** Creates a file on disk directly (bypassing FSAF) with optional content. */
  fun createOnDisk(relativePath: String, content: String? = null): File {
    val file = File(rootDir, relativePath)
    file.parentFile!!.mkdirs()
    if (content != null) {
      file.writeText(content)
    } else {
      file.createNewFile()
    }

    return file
  }

  fun mkdirsOnDisk(relativePath: String): File {
    val dir = File(rootDir, relativePath)
    dir.mkdirs()
    return dir
  }

  /** Writes [content] into [file] via FSAF. */
  fun write(file: AbstractFile, content: String) {
    val outputStream = fileManager.getOutputStreamOrError(file).getOrThrow()

    outputStream.use { it.write(content.toByteArray()) }
  }

  /** Reads [file] via FSAF. */
  fun read(file: AbstractFile): String {
    val inputStream = fileManager.getInputStreamOrError(file).getOrThrow()

    return inputStream.use { it.readBytes().decodeToString() }
  }

  companion object {
    const val BASE_DIR_NAME = "base"

    fun newFileManager(
      strategy: BadPathSymbolResolutionStrategy = BadPathSymbolResolutionStrategy.ReplaceBadSymbols
    ): FileManager {
      return FileManager(
        InstrumentationRegistry.getInstrumentation().targetContext,
        badPathSymbolResolutionStrategy = strategy,
        pathBasedDocumentIdAuthorities = PATH_BASED_AUTHORITIES,
        fatFileNameAuthorities = FAT_FILE_NAME_AUTHORITIES
      )
    }

    /** The real defaults plus the test provider that uses path-based ids */
    val PATH_BASED_AUTHORITIES =
      FileManager.DEFAULT_PATH_BASED_DOCUMENT_ID_AUTHORITIES + PathIdDocumentsProvider.AUTHORITY

    /** The real defaults plus the test provider that replaces FAT-invalid characters like them */
    val FAT_FILE_NAME_AUTHORITIES =
      FileManager.DEFAULT_FAT_FILE_NAME_AUTHORITIES + PathIdDocumentsProvider.AUTHORITY

    /** "a/b/c.txt" -> [Dir(a), Dir(b), File(c.txt)]. The last segment is a file iff it has a dot. */
    fun segments(path: String): List<Segment> {
      val names = path.split('/').filter { it.isNotEmpty() }
      return names.mapIndexed { index, name ->
        if (index == names.lastIndex && name.contains('.')) FileSegment(name) else DirectorySegment(name)
      }
    }
  }
}
