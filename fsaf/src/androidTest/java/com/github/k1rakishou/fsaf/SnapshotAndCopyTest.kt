package com.github.k1rakishou.fsaf

import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
