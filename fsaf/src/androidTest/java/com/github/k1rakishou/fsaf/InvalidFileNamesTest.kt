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
 * ExternalStorageProvider replaces characters that are invalid on FAT with '_' when creating a
 * document (the path-id test provider emulates it). [BadPathSymbolResolutionStrategy] decides what
 * FSAF does with such names for providers that do that: reject them up front, replace them the same
 * way (the default), or pass them through. Other providers and raw files keep the names as they are.
 * */
@RunWith(Parameterized::class)
class InvalidFileNamesTest(private val backend: Backend) {
  private val env = TestEnvironment(backend, BadPathSymbolResolutionStrategy.ThrowAnException)
  private val fm = env.fileManager

  /** Whether the backend's provider changes such names (and so FSAF handles them) */
  private val providerChangesNames = backend == Backend.SafPathIds
  private val rejects = providerChangesNames

  @Test
  fun testProvider_replacesInvalidCharacters_likeTheRealOne() {
    if (!providerChangesNames) {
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
        @Suppress("DEPRECATION")
        assertThrows(FsafException.InvalidFileName::class.java) { fm.create(env.baseDir, segments) }
      } else {
        fm.createOrError(env.baseDir, segments).getOrThrow()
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
      fm.createOrError(env.baseDir, segments("a:b/file.txt")).getOrThrow()
      assertTrue(env.rootDir.resolve("a:b/file.txt").isFile)
    }
  }

  @Test
  fun snapshotCreate_withInvalidName() {
    if (!backend.isSaf) {
      return
    }

    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    if (rejects) {
      assertTrue(snapshot.createOrError(env.baseDir, segments("dir/a:b.txt")).exceptionOrNull() is FsafException.InvalidFileName)
      assertFalse(env.rootDir.resolve("dir").exists())
    } else {
      snapshot.createOrError(env.baseDir, segments("dir/a:b.txt")).getOrThrow()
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

  // ReplaceBadSymbols (the default)

  @Test
  fun replace_createdUnderTheProvidersName() {
    val env = TestEnvironment(backend)
    val fm = env.fileManager

    for (name in INVALID_NAMES) {
      val created = fm.createOrError(env.baseDir, listOf(DirectorySegment("dir"), FileSegment(name))).getOrThrow()
      val expectedName = expectedNameOnDisk(name)

      assertTrue("'$expectedName' not on disk", env.rootDir.resolve("dir/$expectedName").isFile)
      assertEquals(expectedName, fm.getNameOrError(created).getOrThrow())
      assertTrue("'$name' not found", fm.exists(env.baseDir.clone(DirectorySegment("dir"), FileSegment(name))))
    }

    // Nothing else, e.g. no "name (1)" duplicates
    assertEquals(INVALID_NAMES.map { name -> expectedNameOnDisk(name) }.toSet(), env.rootDir.resolve("dir").list()!!.toSet())
  }

  @Test
  fun replace_lookupsFindWhatWasCreated() {
    val env = TestEnvironment(backend)
    val fm = env.fileManager

    val created = fm.createOrError(env.baseDir, segments("dir/a:b.txt")).getOrThrow()
    env.write(created, "content")

    val clone = env.baseDir.clone(segments("dir/a:b.txt"))
    assertTrue(fm.exists(clone))
    assertTrue(fm.isFile(clone))
    assertEquals("content", env.read(clone))
    assertEquals(expectedNameOnDisk("a:b.txt"), fm.getNameOrError(clone).getOrThrow())
    assertTrue(fm.areTheSame(created, clone))
    if (backend == Backend.SafPathIds) {
      // Both refer to the same document id, so they are equal without asking the provider
      assertEquals(created, clone)
    }

    val dir = env.baseDir.clone(segments("dir"))
    val found = fm.findFileOrError(dir, "a:b.txt").getOrThrow()
    assertNotNull(found)
    assertEquals("content", env.read(found!!))

    // Creating it again reuses it
    fm.createOrError(env.baseDir, segments("dir/a:b.txt")).getOrThrow()
    assertEquals(listOf(expectedNameOnDisk("a:b.txt")), env.rootDir.resolve("dir").list()!!.toList())
  }

  @Test
  fun replace_directoryNames() {
    val env = TestEnvironment(backend)
    val fm = env.fileManager

    fm.createOrError(env.baseDir, segments("a:b/c?d/file.txt")).getOrThrow()

    val expectedPath = "${expectedNameOnDisk("a:b")}/${expectedNameOnDisk("c?d")}/file.txt"
    assertTrue("'$expectedPath' not on disk", env.rootDir.resolve(expectedPath).isFile)
    assertTrue(fm.exists(env.baseDir.clone(segments("a:b/c?d/file.txt"))))
    assertEquals(1, env.rootDir.list()!!.size)
  }

  @Test
  fun replace_snapshot() {
    if (!backend.isSaf) {
      return
    }

    val env = TestEnvironment(backend)
    val fm = env.fileManager
    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    snapshot.createOrError(env.baseDir, segments("dir/a:b.txt")).getOrThrow()
    assertTrue(env.rootDir.resolve("dir/${expectedNameOnDisk("a:b.txt")}").isFile)

    val clone = env.baseDir.clone(segments("dir/a:b.txt"))
    assertTrue(snapshot.exists(clone))
    assertEquals(expectedNameOnDisk("a:b.txt"), snapshot.getNameOrError(clone).getOrThrow())

    val dir = snapshot.findFileOrError(env.baseDir, "dir").getOrThrow()!!
    assertNotNull(snapshot.findFileOrError(dir, "a:b.txt").getOrThrow())

    // A new snapshot only knows the names from the provider's listing
    val newSnapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()
    assertTrue(newSnapshot.exists(clone))
    val newDir = newSnapshot.findFileOrError(env.baseDir, "dir").getOrThrow()!!
    assertNotNull(newSnapshot.findFileOrError(newDir, "a:b.txt").getOrThrow())
  }

  @Test
  fun replace_copyDirectoryWithContent() {
    if (backend != Backend.RawFiles) {
      // The source must be able to have such names
      return
    }

    env.createOnDisk("src/ok.txt", "ok")
    env.createOnDisk("src/su:b/a:b.txt", "invalid")
    val source = env.baseDir.clone(segments("src"))

    val destEnv = TestEnvironment(Backend.SafPathIds)
    val fm = TestEnvironment.newFileManager()

    // Twice: the second time everything already exists and has to be found under the new names
    repeat(2) {
      fm.copyDirectoryWithContentOrError(source, destEnv.baseDir, recursively = true).getOrThrow()
    }

    assertEquals(setOf("ok.txt", "su_b"), destEnv.rootDir.list()!!.toSet())
    assertEquals(listOf("a_b.txt"), destEnv.rootDir.resolve("su_b").list()!!.toList())
    assertEquals("invalid", destEnv.rootDir.resolve("su_b/a_b.txt").readText())
  }

  // Ignore

  @Test
  fun ignore_providerChangesTheName() {
    val env = TestEnvironment(backend, BadPathSymbolResolutionStrategy.Ignore)
    val fm = env.fileManager

    fm.createOrError(env.baseDir, segments("dir/a:b.txt")).getOrThrow()

    if (providerChangesNames) {
      // What FSAF can't help with in this mode: the file exists under a different name
      assertTrue(env.rootDir.resolve("dir/a_b.txt").isFile)
      assertFalse(fm.exists(env.baseDir.clone(segments("dir/a:b.txt"))))
    } else {
      assertTrue(env.rootDir.resolve("dir/a:b.txt").isFile)
      assertTrue(fm.exists(env.baseDir.clone(segments("dir/a:b.txt"))))
    }
  }

  /** What the name ends up as on disk with ReplaceBadSymbols */
  private fun expectedNameOnDisk(name: String): String {
    if (!providerChangesNames) {
      return name
    }

    return name.map { ch -> if (ch.code < 0x20 || ch.code == 0x7F || ch in "\"*/:<>?\\|") '_' else ch }.joinToString("")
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
