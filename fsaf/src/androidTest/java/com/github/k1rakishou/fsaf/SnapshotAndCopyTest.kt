package com.github.k1rakishou.fsaf

import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class SnapshotAndCopyTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  @Test
  fun snapshot_seesExistingFiles() {
    env.createOnDisk("a/b/file1.txt", "1")
    env.createOnDisk("file2.txt", "22")

    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()
    val file1 = env.baseDir.clone(segments("a/b/file1.txt"))

    assertTrue(snapshot.exists(file1))
    assertTrue(snapshot.isFile(file1))
    assertEquals(1L, snapshot.getLength(file1))
    assertEquals("file1.txt", snapshot.getNameOrError(file1).getOrThrow())
    assertFalse(snapshot.exists(env.baseDir.clone(segments("a/b/missing.txt"))))
  }

  @Test
  fun snapshot_rootExists() {
    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    assertTrue(snapshot.exists(env.baseDir))
    assertTrue(snapshot.isDirectory(env.baseDir))
  }

  @Test
  fun B24_snapshot_ofUnflattenedSubDirectory_snapshotsThatDirectory() {
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("sub/inner/file.txt", "1")
    env.createOnDisk("outside.txt", "2")

    val snapshot = fm.createSnapshotOrError(env.baseDir.clone(segments("sub")), includeSubDirs = true).getOrThrow()
    val listed = snapshot.listFilesOrError(fm.flattenSegmentsOrError(env.baseDir.clone(segments("sub"))).getOrThrow()!!).getOrThrow()

    assertEquals(listOf("inner"), listed.map { snapshot.getNameOrError(it).getOrThrow() })
  }

  @Test
  fun snapshot_filesReturnedBySnapshot_canBeUsedWithIt() {
    env.createOnDisk("a/b/file.txt", "123")

    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    val a = snapshot.listFilesOrError(env.baseDir).getOrThrow().single()
    assertEquals("a", snapshot.getNameOrError(a).getOrThrow())

    val b = snapshot.findFileOrError(a, "b").getOrThrow()!!
    assertTrue(snapshot.isDirectory(b))

    // Listed file + segments
    val viaSegments = b.clone(FileSegment("file.txt"))
    assertTrue(snapshot.exists(viaSegments))
    assertEquals(3L, snapshot.getLength(viaSegments))

    val flattened = snapshot.flattenSegmentsOrError(env.baseDir.clone(segments("a/b/file.txt"))).getOrThrow()!!
    assertEquals("123", snapshot.getInputStreamOrError(flattened).getOrThrow().use { it.readBytes().decodeToString() })
  }

  @Test
  fun snapshot_deleteDirectory_removesEverythingBelowIt() {
    env.createOnDisk("a/b/file.txt")
    env.createOnDisk("a/other.txt")

    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()
    snapshot.deleteOrError(env.baseDir.clone(segments("a"))).getOrThrow()

    assertFalse(env.rootDir.resolve("a").exists())
    assertFalse(snapshot.exists(env.baseDir.clone(segments("a"))))
    assertFalse(snapshot.exists(env.baseDir.clone(segments("a/b/file.txt"))))
    assertTrue(snapshot.listFilesOrError(env.baseDir).getOrThrow().isEmpty())
  }

  @Test
  fun snapshot_create_makesIntermediateDirectoriesVisible() {
    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    snapshot.createOrError(env.baseDir, segments("x/y/file.txt")).getOrThrow()

    assertTrue(snapshot.isDirectory(env.baseDir.clone(segments("x"))))
    assertTrue(snapshot.isDirectory(env.baseDir.clone(segments("x/y"))))
    assertTrue(snapshot.isFile(env.baseDir.clone(segments("x/y/file.txt"))))
    assertEquals(listOf("y"), snapshot.listFilesOrError(env.baseDir.clone(segments("x"))).getOrThrow().map { snapshot.getNameOrError(it).getOrThrow() })
  }

  @Test
  fun snapshot_fileOutsideOfSnapshot_doesNotExist() {
    // For RawFiles createSnapshot() returns the plain RawFileManager on purpose (no boundary)
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("inside/file.txt")
    env.createOnDisk("outside/file.txt")

    val snapshot = fm.createSnapshotOrError(env.baseDir.clone(segments("inside")), includeSubDirs = true).getOrThrow()

    assertFalse(snapshot.exists(env.baseDir.clone(segments("outside/file.txt"))))
  }

  @Test
  fun snapshot_createWriteAndRead() {
    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    val file = snapshot.createOrError(env.baseDir, segments("new/file.txt")).getOrThrow()
    snapshot.getOutputStreamOrError(file).getOrThrow().use { it.write("content".toByteArray()) }

    assertEquals("content", env.rootDir.resolve("new/file.txt").readText())
    assertEquals("content", snapshot.getInputStreamOrError(file).getOrThrow().use { it.readBytes().decodeToString() })
  }

  @Test
  fun B5_snapshot_deleteContent_returnsTrueAndDeletesEverything() {
    env.createOnDisk("a/b/file1.txt")
    env.createOnDisk("a/file2.txt")
    env.createOnDisk("file3.txt")

    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    snapshot.deleteContentOrError(env.baseDir).getOrThrow()
    assertEquals(0, env.rootDir.list()!!.size)
  }

  @Test
  fun B6_snapshot_deleteMissingFile_returnsTrue() {
    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()

    snapshot.deleteOrError(env.baseDir.clone(FileSegment("missing.txt"))).getOrThrow()
  }

  @Test
  fun B12_snapshot_getOutputStream_withoutWritePermission_returnsNull() {
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("file.txt", "content")
    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()
    env.revokeWritePermission()

    assertTrue(snapshot.getOutputStreamOrError(env.baseDir.clone(FileSegment("file.txt"))).exceptionOrNull() is FsafException.NoPermission)
    assertEquals("content", env.rootDir.resolve("file.txt").readText())
  }

  @Test
  fun copyDirectoryWithContent_intoEveryOtherBackend() {
    env.createOnDisk("src/file0.txt", "0")
    env.createOnDisk("src/d1/file1.txt", "1")
    env.createOnDisk("src/d1/d2/file2.txt", "2")
    env.mkdirsOnDisk("src/empty")
    val source = env.baseDir.clone(segments("src"))

    for (destBackend in Backend.entries) {
      val destEnv = if (destBackend == backend) env else TestEnvironment(destBackend)
      val dest = destEnv.fileManager.createOrError(destEnv.baseDir, segments("dest_from_$backend")).getOrThrow()

      fm.copyDirectoryWithContentOrError(source, dest, recursively = true).getOrThrow()

      val destRoot = destEnv.rootDir.resolve("dest_from_$backend")
      assertEquals("0", destRoot.resolve("file0.txt").readText())
      assertEquals("1", destRoot.resolve("d1/file1.txt").readText())
      assertEquals("2", destRoot.resolve("d1/d2/file2.txt").readText())
      assertTrue(destRoot.resolve("empty").isDirectory)
    }
  }

  @Test
  fun copyDirectoryWithContent_intoNonEmptyDestination_mergesAndOverwrites() {
    env.createOnDisk("src/same.txt", "new")
    env.createOnDisk("src/d1/inner.txt", "inner")
    env.createOnDisk("dest/same.txt", "old content that is longer")
    env.createOnDisk("dest/d1/existing.txt", "keep")
    env.createOnDisk("dest/untouched.txt", "keep")

    fm.copyDirectoryWithContentOrError(
      env.baseDir.clone(segments("src")),
      env.baseDir.clone(segments("dest")),
      recursively = true
    ).getOrThrow()

    val dest = env.rootDir.resolve("dest")
    assertEquals("new", dest.resolve("same.txt").readText())
    assertEquals("inner", dest.resolve("d1/inner.txt").readText())
    assertEquals("keep", dest.resolve("d1/existing.txt").readText())
    assertEquals("keep", dest.resolve("untouched.txt").readText())
    // No "same (1).txt" or "d1 (1)" duplicates
    assertEquals(setOf("same.txt", "d1", "untouched.txt"), dest.list()!!.toSet())
  }

  @Test
  fun copyDirectoryWithContent_notRecursive_copiesOnlyTopLevel() {
    env.createOnDisk("src/top.txt", "top")
    env.createOnDisk("src/d1/inner.txt", "inner")
    val dest = fm.createOrError(env.baseDir, segments("dest")).getOrThrow()

    fm.copyDirectoryWithContentOrError(env.baseDir.clone(segments("src")), dest, recursively = false).getOrThrow()

    val destDir = env.rootDir.resolve("dest")
    assertEquals("top", destDir.resolve("top.txt").readText())
    assertTrue(destDir.resolve("d1").isDirectory)
    assertEquals(0, destDir.resolve("d1").list()!!.size)
  }

  @Test
  fun B17_copyDirectoryWithContent_progressReachesTotal() {
    env.createOnDisk("src/file0.txt", "0")
    env.createOnDisk("src/d1/file1.txt", "1")
    val source = env.baseDir.clone(segments("src"))
    val dest = fm.createOrError(env.baseDir, segments("dest")).getOrThrow()

    val progress = mutableListOf<Pair<Int, Int>>()
    fm.copyDirectoryWithContentOrError(source, dest, recursively = true) { copied, total ->
      progress += copied to total
      false
    }.getOrThrow()

    val (lastCopied, total) = progress.last()
    assertEquals("progress=$progress", total, lastCopied)
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
