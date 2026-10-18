@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import android.provider.DocumentsContract
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.ExternalFile
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Hammers FileManagers from many threads (there's no global lock anymore, see T1-T5 in
 * FINDINGS.md).
 * */
@RunWith(Parameterized::class)
class ConcurrencyTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  @Test
  fun T3_T4_concurrentCreateOfSamePath_createsExactlyOneOfEach() {
    repeat(ROUNDS) { round ->
      val results = runConcurrently(THREADS) {
        fm.create(env.baseDir, segments("round$round/a/b/file.txt"))
      }

      assertTrue("create returned null in round $round", results.all { it != null })

      // No "a (1)", "b (1)" or "file (1).txt" duplicates
      var dir = env.rootDir.resolve("round$round")
      for (expected in listOf("a", "b", "file.txt")) {
        assertEquals("round $round in $dir", listOf(expected), dir.list()!!.toList())
        dir = File(dir, expected)
      }
    }
  }

  @Test
  fun T3_concurrentCreateOfSamePath_fromSeparateFileManagers_createsExactlyOneOfEach() {
    // Each thread has its own FileManager (like separate components of an app)
    val managers = (0 until THREADS).map { TestEnvironment.newFileManager() }

    repeat(ROUNDS) { round ->
      val results = runConcurrently(THREADS) { thread ->
        val manager = managers[thread]
        val baseDir = if (backend.isSaf) manager.fromUri(env.treeUri())!! else manager.fromRawFile(env.rootDir)
        manager.create(baseDir, segments("round$round/a/b/file.txt"))
      }

      assertTrue("create returned null in round $round", results.all { it != null })

      var dir = env.rootDir.resolve("round$round")
      for (expected in listOf("a", "b", "file.txt")) {
        assertEquals("round $round in $dir", listOf(expected), dir.list()!!.toList())
        dir = File(dir, expected)
      }
    }
  }

  @Test
  fun T7_concurrentCreateOfSamePath_throughDifferentTreesOfSameDir_createsExactlyOneOfEach() {
    if (!backend.isSaf) {
      return
    }

    // The same directory reached through two different trees (e.g. the user granted both a folder
    // and its parent): same document, different uris
    val sub = fm.create(env.baseDir, segments("sub"))!! as ExternalFile
    val subDocId = DocumentsContract.getDocumentId(sub.getUri())
    val throughParentTree = fm.fromUri(sub.getUri())!!
    val throughOwnTree = fm.fromUri(DocumentsContract.buildTreeDocumentUri(backend.authority, subDocId))!!
    assertNotEquals(throughParentTree.getFullPath(), throughOwnTree.getFullPath())

    repeat(ROUNDS) { round ->
      val results = runConcurrently(THREADS) { thread ->
        val baseDir = if (thread % 2 == 0) throughParentTree else throughOwnTree
        fm.create(baseDir, segments("round$round/a/b/file.txt"))
      }

      assertTrue("create returned null in round $round", results.all { it != null })

      var dir = env.rootDir.resolve("sub/round$round")
      for (expected in listOf("a", "b", "file.txt")) {
        assertEquals("round $round in $dir", listOf(expected), dir.list()!!.toList())
        dir = File(dir, expected)
      }
    }
  }

  @Test
  fun concurrentCreateOfDifferentFiles_inSameDirectory_allSucceed() {
    val dir = fm.create(env.baseDir, segments("dir"))!!

    runConcurrently(THREADS) { thread ->
      for (i in 0 until FILES_PER_THREAD) {
        val file = fm.create(dir, FileSegment("t${thread}_$i.txt"))!!
        env.write(file, "$thread/$i")
      }
    }

    val names = env.rootDir.resolve("dir").list()!!.toSet()
    assertEquals(THREADS * FILES_PER_THREAD, names.size)

    for (thread in 0 until THREADS) {
      for (i in 0 until FILES_PER_THREAD) {
        assertEquals("$thread/$i", env.rootDir.resolve("dir/t${thread}_$i.txt").readText())
      }
    }
  }

  @Test
  fun concurrentReadsAndWrites_ofDifferentFiles_areConsistent() {
    val files = (0 until THREADS).map { i ->
      fm.create(env.baseDir, segments("dir$i/file.txt"))!!
    }

    runConcurrently(THREADS) { thread ->
      val file = files[thread]
      repeat(20) { iteration ->
        val content = "thread=$thread iteration=$iteration"
        env.write(file, content)
        assertEquals(content, env.read(file))
        assertTrue(fm.exists(file))
        assertEquals(content.length.toLong(), fm.getLength(file))
        fm.listFiles(env.baseDir)
      }
    }
  }

  @Test
  fun concurrentCreateAndDelete_doNotCrash() {
    runConcurrently(THREADS) { thread ->
      repeat(20) { iteration ->
        val file: AbstractFile = fm.create(env.baseDir, segments("shared/t$thread/f$iteration.txt"))!!
        fm.listFiles(env.baseDir.clone(segments("shared")))
        assertTrue(fm.delete(file))
      }
    }
  }

  /**
   * Runs [block] on [threads] threads that all start at the same moment (to maximize contention).
   * Rethrows the first failure.
   * */
  private fun <T> runConcurrently(threads: Int, block: (threadIndex: Int) -> T): List<T> {
    val executor = Executors.newFixedThreadPool(threads)
    val startGate = CountDownLatch(1)

    try {
      val futures = (0 until threads).map { index ->
        executor.submit<T> {
          startGate.await()
          block(index)
        }
      }

      startGate.countDown()
      return futures.map { it.get(60, TimeUnit.SECONDS) }
    } finally {
      executor.shutdownNow()
    }
  }

  companion object {
    private const val THREADS = 8
    private const val ROUNDS = 10
    private const val FILES_PER_THREAD = 15

    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
