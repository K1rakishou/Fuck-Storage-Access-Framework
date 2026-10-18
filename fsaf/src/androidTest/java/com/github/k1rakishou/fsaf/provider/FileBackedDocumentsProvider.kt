package com.github.k1rakishou.fsaf.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.content.ContentResolver
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A minimal DocumentsProvider backed by a directory in the test app's private storage. Lets
 * instrumented tests exercise the real SAF code paths (ContentResolver -> binder -> provider)
 * without a UI directory picker or persisted permissions (same-UID callers are always allowed).
 *
 * Mimics ExternalStorageProvider where it matters: creating a document with a name that already
 * exists produces "name (1).ext" instead of failing, and `selection` is ignored by child queries
 * (the DocumentsProvider base class drops it).
 *
 * Subclasses decide how document ids map to files (path-based or opaque).
 *
 * The providers run in their own process (see the androidTest manifest) so that every call from
 * the tests is a real binder IPC, like with real providers. Tests control them through
 * [ContentResolver.call] (see [ProviderControl]).
 * */
abstract class FileBackedDocumentsProvider : DocumentsProvider() {

  val rootDir: File by lazy { rootDirFor(context!!.filesDir, javaClass) }

  protected abstract fun docIdFor(file: File): String

  @Throws(FileNotFoundException::class)
  protected abstract fun fileFor(docId: String): File

  /** Called when tests wipe the root directory, so subclasses can drop cached id mappings. */
  protected open fun onReset() {}

  /** The name a document requested as [displayName] is actually created with */
  protected open fun nameForCreate(displayName: String): String = displayName

  /** Makes child listings slow, to test that a slow call doesn't block others */
  @Volatile
  private var listingDelayMs = 0L

  /**
   * The test app and the providers run as the same uid, so the system never enforces uri grants
   * on them. When true, write opens throw a SecurityException, like they do for an app whose write
   * grant was revoked.
   * */
  @Volatile
  private var readOnly = false

  /** findDocumentPath() is optional for providers, tests can turn it off */
  @Volatile
  private var findPathSupported = true

  override fun onCreate(): Boolean = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    when (method) {
      METHOD_RESET -> {
        reset()
        return Bundle()
      }
      METHOD_GET_STATS -> return stats.toBundle()
      METHOD_RESET_STATS -> {
        stats.reset()
        return Bundle()
      }
      METHOD_SET_LISTING_DELAY -> {
        listingDelayMs = arg?.toLong() ?: 0L
        return Bundle()
      }
      METHOD_SET_READ_ONLY -> {
        readOnly = arg.toBoolean()
        return Bundle()
      }
      METHOD_SET_FIND_PATH_SUPPORTED -> {
        findPathSupported = arg.toBoolean()
        return Bundle()
      }
    }

    return super.call(method, arg, extras)
  }

  override fun queryRoots(projection: Array<out String>?): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
    cursor.newRow()
      .add(Root.COLUMN_ROOT_ID, ROOT_ID)
      .add(Root.COLUMN_DOCUMENT_ID, docIdFor(rootDir))
      .add(Root.COLUMN_TITLE, javaClass.simpleName)
      .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
    return cursor
  }

  override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
    stats.queryDocument.incrementAndGet()

    val file = fileFor(documentId)
    if (!file.exists()) {
      throw FileNotFoundException("Document $documentId does not exist")
    }

    val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
    addRow(cursor, file)
    return cursor
  }

  override fun queryChildDocuments(
    parentDocumentId: String,
    projection: Array<out String>?,
    sortOrder: String?
  ): Cursor {
    stats.queryChildDocuments.incrementAndGet()

    if (listingDelayMs > 0) {
      Thread.sleep(listingDelayMs)
    }

    val parent = fileFor(parentDocumentId)
    if (!parent.exists()) {
      // Like ExternalStorageProvider: the client gets no cursor at all
      throw FileNotFoundException("Document $parentDocumentId does not exist")
    }

    val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
    parent.listFiles()?.forEach { child ->
      stats.childRowsReturned.incrementAndGet()
      addRow(cursor, child)
    }

    return cursor
  }

  override fun openDocument(
    documentId: String,
    mode: String,
    signal: CancellationSignal?
  ): ParcelFileDescriptor {
    stats.openDocument.incrementAndGet()

    if (readOnly && mode != "r") {
      throw SecurityException("Write access to $documentId was revoked")
    }

    // Several real providers don't truncate on plain "w" (only on "wt"), so writing shorter
    // content into an existing file leaves the old tail behind. Emulate that so FSAF has to ask
    // for truncation explicitly.
    val parsedMode = if (mode == "w") {
      ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE
    } else {
      ParcelFileDescriptor.parseMode(mode)
    }

    return ParcelFileDescriptor.open(fileFor(documentId), parsedMode)
  }

  override fun createDocument(
    parentDocumentId: String,
    mimeType: String,
    displayName: String
  ): String {
    stats.createDocument.incrementAndGet()

    val parent = fileFor(parentDocumentId)
    val isDir = mimeType == Document.MIME_TYPE_DIR

    synchronized(this) {
      val file = uniqueFile(parent, nameForCreate(displayName), isDir)
      val created = if (isDir) file.mkdir() else file.createNewFile()
      if (!created) {
        throw IllegalStateException("Failed to create ${file.absolutePath}")
      }

      return docIdFor(file)
    }
  }

  override fun deleteDocument(documentId: String) {
    stats.deleteDocument.incrementAndGet()

    val file = fileFor(documentId)
    if (!file.deleteRecursively()) {
      throw IllegalStateException("Failed to delete ${file.absolutePath}")
    }
  }

  override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path {
    if (!findPathSupported) {
      throw UnsupportedOperationException("findDocumentPath not supported")
    }

    val top = if (parentDocumentId != null) fileFor(parentDocumentId) else rootDir

    // From the child up to top, then reversed
    val ids = mutableListOf<String>()
    var current: File? = fileFor(childDocumentId)
    while (current != null) {
      ids += docIdFor(current)
      if (current.absolutePath == top.absolutePath) {
        break
      }

      current = current.parentFile
    }

    if (current == null) {
      throw FileNotFoundException("$childDocumentId is not inside $parentDocumentId")
    }

    return DocumentsContract.Path(if (parentDocumentId == null) ROOT_ID else null, ids.reversed())
  }

  override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
    return try {
      val parentPath = fileFor(parentDocumentId).canonicalPath
      val childPath = fileFor(documentId).canonicalPath
      childPath == parentPath || childPath.startsWith(parentPath + File.separator)
    } catch (error: FileNotFoundException) {
      false
    }
  }

  override fun getDocumentType(documentId: String): String {
    // Overridden so that internal type lookups by the framework don't show up in queryDocument
    // stats.
    return mimeTypeOf(fileFor(documentId))
  }

  fun reset() {
    listingDelayMs = 0L
    readOnly = false
    findPathSupported = true
    rootDir.deleteRecursively()
    rootDir.mkdirs()
    onReset()
    stats.reset()
  }

  private fun addRow(cursor: MatrixCursor, file: File) {
    var flags = Document.FLAG_SUPPORTS_DELETE
    flags = if (file.isDirectory) {
      flags or Document.FLAG_DIR_SUPPORTS_CREATE
    } else {
      flags or Document.FLAG_SUPPORTS_WRITE
    }

    cursor.newRow()
      .add(Document.COLUMN_DOCUMENT_ID, docIdFor(file))
      .add(Document.COLUMN_DISPLAY_NAME, file.name)
      .add(Document.COLUMN_MIME_TYPE, mimeTypeOf(file))
      .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
      .add(Document.COLUMN_FLAGS, flags)
      .add(Document.COLUMN_SIZE, if (file.isDirectory) null else file.length())
  }

  private fun mimeTypeOf(file: File): String {
    if (file.isDirectory) {
      return Document.MIME_TYPE_DIR
    }

    val extension = file.extension.lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
      ?: "application/octet-stream"
  }

  /** Same naming scheme as ExternalStorageProvider (FileUtils.buildUniqueFile). */
  private fun uniqueFile(parent: File, displayName: String, isDir: Boolean): File {
    val (base, ext) = if (isDir || !displayName.contains('.')) {
      displayName to ""
    } else {
      displayName.substringBeforeLast('.') to "." + displayName.substringAfterLast('.')
    }

    var file = File(parent, displayName)
    var n = 0
    while (file.exists()) {
      n++
      file = File(parent, "$base ($n)$ext")
    }

    return file
  }

  /** Per-provider-class counters of the calls that cross the binder. */
  class Stats {
    val queryDocument = AtomicInteger()
    val queryChildDocuments = AtomicInteger()
    val childRowsReturned = AtomicInteger()
    val openDocument = AtomicInteger()
    val createDocument = AtomicInteger()
    val deleteDocument = AtomicInteger()

    /** Total number of IPC round trips that hit the provider. */
    fun totalCalls(): Int {
      return queryDocument.get() + queryChildDocuments.get() + openDocument.get() +
        createDocument.get() + deleteDocument.get()
    }

    fun toBundle(): Bundle {
      return Bundle().apply {
        putInt("queryDocument", queryDocument.get())
        putInt("queryChildDocuments", queryChildDocuments.get())
        putInt("childRowsReturned", childRowsReturned.get())
        putInt("openDocument", openDocument.get())
        putInt("createDocument", createDocument.get())
        putInt("deleteDocument", deleteDocument.get())
      }
    }

    fun reset() {
      queryDocument.set(0)
      queryChildDocuments.set(0)
      childRowsReturned.set(0)
      openDocument.set(0)
      createDocument.set(0)
      deleteDocument.set(0)
    }

    override fun toString(): String {
      return "queryDocument=${queryDocument.get()}, " +
        "queryChildDocuments=${queryChildDocuments.get()} (rows=${childRowsReturned.get()}), " +
        "openDocument=${openDocument.get()}, createDocument=${createDocument.get()}, " +
        "deleteDocument=${deleteDocument.get()}"
    }
  }

  protected abstract val stats: Stats

  companion object {
    const val METHOD_RESET = "fsaf_test_reset"
    const val METHOD_GET_STATS = "fsaf_test_get_stats"
    const val METHOD_RESET_STATS = "fsaf_test_reset_stats"
    const val METHOD_SET_LISTING_DELAY = "fsaf_test_set_listing_delay"
    const val METHOD_SET_READ_ONLY = "fsaf_test_set_read_only"
    const val METHOD_SET_FIND_PATH_SUPPORTED = "fsaf_test_set_find_path_supported"
    private const val ROOT_ID = "root"

    fun rootDirFor(filesDir: File, providerClass: Class<*>): File {
      return File(filesDir, "provider_${providerClass.simpleName}")
    }

    fun statsFromBundle(bundle: Bundle): Stats {
      return Stats().apply {
        queryDocument.set(bundle.getInt("queryDocument"))
        queryChildDocuments.set(bundle.getInt("queryChildDocuments"))
        childRowsReturned.set(bundle.getInt("childRowsReturned"))
        openDocument.set(bundle.getInt("openDocument"))
        createDocument.set(bundle.getInt("createDocument"))
        deleteDocument.set(bundle.getInt("deleteDocument"))
      }
    }

    private val DEFAULT_ROOT_PROJECTION = arrayOf(
      Root.COLUMN_ROOT_ID,
      Root.COLUMN_DOCUMENT_ID,
      Root.COLUMN_TITLE,
      Root.COLUMN_FLAGS
    )

    private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
      Document.COLUMN_DOCUMENT_ID,
      Document.COLUMN_DISPLAY_NAME,
      Document.COLUMN_MIME_TYPE,
      Document.COLUMN_LAST_MODIFIED,
      Document.COLUMN_FLAGS,
      Document.COLUMN_SIZE
    )
  }
}
