@file:Suppress("DEPRECATION")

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

    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)
    val file1 = env.baseDir.clone(segments("a/b/file1.txt"))

    assertTrue(snapshot.exists(file1))
    assertTrue(snapshot.isFile(file1))
    assertEquals(1L, snapshot.getLength(file1))
    assertEquals("file1.txt", snapshot.getName(file1))
    assertFalse(snapshot.exists(env.baseDir.clone(segments("a/b/missing.txt"))))
  }

  @Test
  fun snapshot_rootExists() {
    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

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

    val snapshot = fm.createSnapshot(env.baseDir.clone(segments("sub")), includeSubDirs = true)
    val listed = snapshot.listFiles(fm.flattenSegments(env.baseDir.clone(segments("sub")))!!)

    assertEquals(listOf("inner"), listed.map { snapshot.getName(it) })
  }

  @Test
  fun snapshot_filesReturnedBySnapshot_canBeUsedWithIt() {
    env.createOnDisk("a/b/file.txt", "123")

    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    val a = snapshot.listFiles(env.baseDir).single()
    assertEquals("a", snapshot.getName(a))

    val b = snapshot.findFile(a, "b")!!
    assertTrue(snapshot.isDirectory(b))

    // Listed file + segments
    val viaSegments = b.clone(FileSegment("file.txt"))
    assertTrue(snapshot.exists(viaSegments))
    assertEquals(3L, snapshot.getLength(viaSegments))

    val flattened = snapshot.flattenSegments(env.baseDir.clone(segments("a/b/file.txt")))!!
    assertEquals("123", snapshot.getInputStream(flattened)!!.use { it.readBytes().decodeToString() })
  }

  @Test
  fun snapshot_deleteDirectory_removesEverythingBelowIt() {
    env.createOnDisk("a/b/file.txt")
    env.createOnDisk("a/other.txt")

    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)
    assertTrue(snapshot.delete(env.baseDir.clone(segments("a"))))

    assertFalse(env.rootDir.resolve("a").exists())
    assertFalse(snapshot.exists(env.baseDir.clone(segments("a"))))
    assertFalse(snapshot.exists(env.baseDir.clone(segments("a/b/file.txt"))))
    assertTrue(snapshot.listFiles(env.baseDir).isEmpty())
  }

  @Test
  fun snapshot_create_makesIntermediateDirectoriesVisible() {
    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    snapshot.create(env.baseDir, segments("x/y/file.txt"))!!

    assertTrue(snapshot.isDirectory(env.baseDir.clone(segments("x"))))
    assertTrue(snapshot.isDirectory(env.baseDir.clone(segments("x/y"))))
    assertTrue(snapshot.isFile(env.baseDir.clone(segments("x/y/file.txt"))))
    assertEquals(listOf("y"), snapshot.listFiles(env.baseDir.clone(segments("x"))).map { snapshot.getName(it) })
  }

  @Test
  fun snapshot_fileOutsideOfSnapshot_doesNotExist() {
    // For RawFiles createSnapshot() returns the plain RawFileManager on purpose (no boundary)
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("inside/file.txt")
    env.createOnDisk("outside/file.txt")

    val snapshot = fm.createSnapshot(env.baseDir.clone(segments("inside")), includeSubDirs = true)

    assertFalse(snapshot.exists(env.baseDir.clone(segments("outside/file.txt"))))
  }

  @Test
  fun snapshot_createWriteAndRead() {
    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    val file = snapshot.create(env.baseDir, segments("new/file.txt"))!!
    snapshot.getOutputStream(file)!!.use { it.write("content".toByteArray()) }

    assertEquals("content", env.rootDir.resolve("new/file.txt").readText())
    assertEquals("content", snapshot.getInputStream(file)!!.use { it.readBytes().decodeToString() })
  }

  @Test
  fun B5_snapshot_deleteContent_returnsTrueAndDeletesEverything() {
    env.createOnDisk("a/b/file1.txt")
    env.createOnDisk("a/file2.txt")
    env.createOnDisk("file3.txt")

    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    assertTrue(snapshot.deleteContent(env.baseDir))
    assertEquals(0, env.rootDir.list()!!.size)
  }

  @Test
  fun B6_snapshot_deleteMissingFile_returnsTrue() {
    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    assertTrue(snapshot.delete(env.baseDir.clone(FileSegment("missing.txt"))))
  }

  @Test
  fun B12_snapshot_getOutputStream_withoutWritePermission_returnsNull() {
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("file.txt", "content")
    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)
    env.revokeWritePermission()

    assertNull(snapshot.getOutputStream(env.baseDir.clone(FileSegment("file.txt"))))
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
      val dest = destEnv.fileManager.create(destEnv.baseDir, segments("dest_from_$backend"))!!

      val result = fm.copyDirectoryWithContent(source, dest, recursively = true)
      assertTrue("copy $backend -> $destBackend failed", result)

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

    assertTrue(fm.copyDirectoryWithContent(
      env.baseDir.clone(segments("src")),
      env.baseDir.clone(segments("dest")),
      recursively = true
    ))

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
    val dest = fm.create(env.baseDir, segments("dest"))!!

    assertTrue(fm.copyDirectoryWithContent(env.baseDir.clone(segments("src")), dest, recursively = false))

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
    val dest = fm.create(env.baseDir, segments("dest"))!!

    val progress = mutableListOf<Pair<Int, Int>>()
    assertTrue(fm.copyDirectoryWithContent(source, dest, recursively = true) { copied, total ->
      progress += copied to total
      false
    })

    val (lastCopied, total) = progress.last()
    assertEquals("progress=$progress", total, lastCopied)
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
