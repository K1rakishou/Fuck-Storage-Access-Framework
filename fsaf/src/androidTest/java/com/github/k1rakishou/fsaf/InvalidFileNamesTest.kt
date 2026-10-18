@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import android.provider.DocumentsContract
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.ExternalFile
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * B27: ExternalStorageProvider replaces characters that are invalid on FAT with '_' when creating a
 * document, so FSAF rejects such names up front for providers that do that (the path-id test
 * provider emulates it). Other providers and raw files keep the names as they are.
 * */
@RunWith(Parameterized::class)
class InvalidFileNamesTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager
  private val rejects = backend == Backend.SafPathIds

  @Test
  fun testProvider_replacesInvalidCharacters_likeTheRealOne() {
    if (!rejects) {
      return
    }

    // What FSAF protects against: the provider silently creates a different name
    val parentUri = (env.baseDir as ExternalFile).getUri()
    val created = DocumentsContract.createDocument(env.context.contentResolver, parentUri, "text/plain", "a:b?.txt")!!
    assertTrue(DocumentsContract.getDocumentId(created).endsWith("/a_b_.txt"))
  }

  @Test
  fun create_withInvalidFileName() {
    for (name in INVALID_NAMES) {
      val segments = listOf(DirectorySegment("dir"), FileSegment(name))

      if (rejects) {
        val error = fm.createOrError(env.baseDir, segments).exceptionOrNull()
        assertTrue("'$name': $error", error is FsafException.InvalidFileName)
        assertEquals(name, (error as FsafException.InvalidFileName).fileName)
        // Checked before creating anything, so not even the parent directory exists
        assertFalse(env.rootDir.resolve("dir").exists())

        // The deprecated nullable API throws it (instead of returning null)
        assertThrows(FsafException.InvalidFileName::class.java) { fm.create(env.baseDir, segments) }
      } else {
        assertNotNull("create failed for '$name'", fm.createOrError(env.baseDir, segments).getOrNull())
        assertTrue("'$name' not on disk", env.rootDir.resolve("dir/$name").isFile)
      }
    }
  }

  @Test
  fun create_withInvalidDirectoryName() {
    if (rejects) {
      assertTrue(fm.createOrError(env.baseDir, segments("a:b/file.txt")).exceptionOrNull() is FsafException.InvalidFileName)
      assertTrue(env.rootDir.list()!!.isEmpty())
    } else {
      assertNotNull(fm.create(env.baseDir, segments("a:b/file.txt")))
      assertTrue(env.rootDir.resolve("a:b/file.txt").isFile)
    }
  }

  @Test
  fun snapshotCreate_withInvalidName() {
    if (!backend.isSaf) {
      return
    }

    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    if (rejects) {
      assertTrue(snapshot.createOrError(env.baseDir, segments("dir/a:b.txt")).exceptionOrNull() is FsafException.InvalidFileName)
      assertFalse(env.rootDir.resolve("dir").exists())
    } else {
      assertNotNull(snapshot.create(env.baseDir, segments("dir/a:b.txt")))
      assertTrue(snapshot.exists(env.baseDir.clone(segments("dir/a:b.txt"))))
    }
  }

  @Test
  fun copyDirectoryWithContent_intoProviderThatRejects_copiesNothing() {
    if (backend != Backend.RawFiles) {
      // The source must be able to have such names
      return
    }

    env.createOnDisk("src/ok.txt", "ok")
    env.createOnDisk("src/sub/a:b.txt", "invalid")
    val source = env.baseDir.clone(segments("src"))

    val destEnv = TestEnvironment(Backend.SafPathIds)
    val error = fm.copyDirectoryWithContentOrError(source, destEnv.baseDir, recursively = true).exceptionOrNull()
    assertTrue("$error", error is FsafException.InvalidFileName)

    assertTrue(destEnv.rootDir.list()!!.isEmpty())
  }

  companion object {
    private val INVALID_NAMES = listOf(
      "colon:.txt", "star*.txt", "question?.txt", "lt<.txt", "gt>.txt", "pipe|.txt", "quote\".txt",
      "backslash\\.txt", "control\u0001.txt"
    )

    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
