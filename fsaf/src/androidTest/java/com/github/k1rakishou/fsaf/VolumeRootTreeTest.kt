package com.github.k1rakishou.fsaf

import android.content.Intent
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.provider.PathIdDocumentsProvider
import com.github.k1rakishou.fsaf.provider.ProviderControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The user picked the root of a storage volume ("primary:" on a real device), so the tree's
 * document id ends with ':' and child ids are "root:a", not "root:/a".
 * */
class VolumeRootTreeTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val fm = TestEnvironment.newFileManager()
  private val provider = ProviderControl.pathIds
  private val treeUri = DocumentsContract.buildTreeDocumentUri(
    PathIdDocumentsProvider.AUTHORITY,
    PathIdDocumentsProvider.ROOT_DOC_ID
  )

  init {
    provider.reset()
    context.grantUriPermission(
      context.packageName,
      treeUri,
      Intent.FLAG_GRANT_READ_URI_PERMISSION or
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    )
  }

  @Test
  fun basicOperations() {
    val baseDir = fm.fromUriOrError(treeUri).getOrThrow()
    val file = fm.createOrError(baseDir, segments("a/b/file.txt")).getOrThrow()
    fm.getOutputStreamOrError(file).getOrThrow().use { it.write("x".toByteArray()) }

    val unflattened = baseDir.clone(segments("a/b/file.txt"))
    assertTrue(fm.exists(unflattened))
    assertEquals(1L, fm.getLength(unflattened))
    assertEquals("x", File(provider.rootDir, "a/b/file.txt").readText())
  }

  @Test
  fun B21_unflattenedFile_equalsCreatedFile() {
    val baseDir = fm.fromUriOrError(treeUri).getOrThrow()
    val created = fm.createOrError(baseDir, segments("a/b/file.txt")).getOrThrow()
    val unflattened = baseDir.clone(segments("a/b/file.txt"))

    // "root:" + "/a/b/file.txt" vs the provider's "root:a/b/file.txt"
    assertEquals(created, unflattened)
    assertEquals(created.hashCode(), unflattened.hashCode())
    assertTrue(fm.areTheSame(created, unflattened))
  }

  @Test
  fun B23_snapshot_seesExistingFiles() {
    File(provider.rootDir, "a/b").mkdirs()
    File(provider.rootDir, "a/b/file.txt").writeText("x")

    val baseDir = fm.fromUriOrError(treeUri).getOrThrow()
    val snapshot = fm.createSnapshotOrError(baseDir, includeSubDirs = true).getOrThrow()

    assertTrue(snapshot.exists(baseDir.clone(segments("a/b/file.txt"))))
  }
}
