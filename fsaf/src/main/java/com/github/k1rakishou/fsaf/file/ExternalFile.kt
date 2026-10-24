package com.github.k1rakishou.fsaf.file

import android.content.Context
import android.net.Uri
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.util.FSAFUtils
import com.github.k1rakishou.fsaf.util.SAFHelper

class ExternalFile internal constructor(
  private val appContext: Context,
  root: Root<CachingDocumentFile>,
  segments: List<Segment>,
  /**
   * Replace characters invalid on FAT in segment names with '_', like the provider does when creating
   * documents (see [com.github.k1rakishou.fsaf.BadPathSymbolResolutionStrategy.ReplaceBadSymbols]).
   * Set by the file managers, inherited by clones.
   * */
  internal val replacesInvalidFileNameChars: Boolean
) : AbstractFile(
  root,
  if (replacesInvalidFileNameChars) SAFHelper.replaceInvalidFatFileNameChars(segments) else segments
) {

  constructor(
    appContext: Context,
    root: Root<CachingDocumentFile>,
    segments: List<Segment> = listOf()
  ) : this(appContext, root, segments, replacesInvalidFileNameChars = false)

  /** [name] the way it ends up as a document name in this file's provider */
  internal fun providerName(name: String): String {
    return if (replacesInvalidFileNameChars) SAFHelper.replaceInvalidFatFileNameChars(name) else name
  }

  /** [providerName] for every segment */
  internal fun providerSegments(segments: List<Segment>): List<Segment> {
    return if (replacesInvalidFileNameChars) SAFHelper.replaceInvalidFatFileNameChars(segments) else segments
  }

  @Suppress("UNCHECKED_CAST")
  override fun getFullPath(): String {
    return getUri().toString()
  }

  @Suppress("UNCHECKED_CAST")
  fun getUri(): Uri {
    val oldRootUri = (root as Root<CachingDocumentFile>).holder.uri()

    if (segments.isEmpty()) {
      return oldRootUri
    }

    val oldRootUriString = oldRootUri.toString()

    val resultPath = buildString {
      append(oldRootUriString)

      // For some reason, when using Uri.Builder().appendPath() or Uri.Builder().appendEncodedPath()
      // (doesn't matter), the builder uses '/' symbols to separate segments instead of '%2F'. This
      // is bad because sometimes such path cannot be used in DocumentFile.fromSingleUri() because
      // all operation on that document file will return null or false. But when using a uri with
      // '%2F' segment separator everything works! So here we have to manually append segments using
      // '%2F' separator so that it can be used further by other functions such as FileManager.fromUri()
      //
      // Names are encoded the same way DocumentsContract encodes document ids, otherwise names with
      // '#', '?' or '%' would break the uri, and the result wouldn't match the provider's real
      // document uri.
      segments.forEach { segment ->
        append(FSAFUtils.ENCODED_SEPARATOR)
        append(Uri.encode(segment.name))
      }
    }

    return Uri.parse(resultPath)
  }

  /**
   * Identifies the document itself: authority + document id, whichever uri form or tree it was
   * reached through. Used by [equals] and [hashCode], so it must not talk to the provider. For
   * opaque document ids a file with segments has a different key than the resolved file (only
   * FileManager.areTheSame() can tell those are the same).
   * */
  internal val documentKey: String by lazy(LazyThreadSafetyMode.PUBLICATION) { keyOf(getUri()) }

  /** [documentKey] of the root, without the segments */
  internal val rootDocumentKey: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
    keyOf(getFileRoot<CachingDocumentFile>().holder.uri())
  }

  private fun keyOf(uri: Uri): String {
    return try {
      uri.authority + "/" + SAFHelper.normalizeDocumentId(SAFHelper.documentIdOf(uri))
    } catch (error: IllegalArgumentException) {
      // Not a document uri, nothing better than the uri itself
      uri.toString()
    }
  }

  @Suppress("UNCHECKED_CAST")
  override fun cloneInternal(newSegments: List<Segment>): ExternalFile = ExternalFile(
    appContext,
    (root as Root<CachingDocumentFile>).clone(),
    segments.toMutableList().apply { addAll(newSegments) },
    replacesInvalidFileNameChars
  )

  override fun getFileManagerId(): FileManagerId = FILE_MANAGER_ID

  companion object {
    private const val TAG = "ExternalFile"
    val FILE_MANAGER_ID = FileManagerId(TAG)
  }
}