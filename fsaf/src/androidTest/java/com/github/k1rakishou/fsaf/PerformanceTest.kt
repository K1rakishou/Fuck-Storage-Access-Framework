package com.github.k1rakishou.fsaf

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.provider.FileBackedDocumentsProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Guards the number of IPC round trips (provider calls) FSAF needs for common operations. Call
 * counts are deterministic, unlike timings, so they make reliable regression tests. Timings are
 * logged under the [BENCH_TAG] tag for before/after comparisons.
 *
 * Budgets for [Backend.SafPathIds] are what path-based document ids allow (lookups without listing
 * directories). Budgets for
 * [Backend.SafOpaqueIds] are what listing-based lookup fundamentally needs (one listing per path
 * segment) and only guard against regressions.
 * */
@RunWith(Parameterized::class)
class PerformanceTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager
  private val pathIds = backend == Backend.SafPathIds

  @Test
  fun exists_ofDeepFile() {
    env.createOnDisk("a/b/c/d/file.txt")
    val file = env.baseDir.clone(segments("a/b/c/d/file.txt"))

    val stats = measure("exists(5 segments deep)") { assertTrue(fm.exists(file)) }

    if (pathIds) {
      assertBudget(stats, maxTotal = 1, maxChildQueries = 0)
    } else {
      assertBudget(stats, maxChildQueries = 5)
    }
  }

  @Test
  fun getLength_inLargeDirectory() {
    for (i in 0 until LARGE_DIR_SIZE) {
      env.createOnDisk("big/file_$i.txt")
    }

    val file = env.baseDir.clone(segments("big/file_${LARGE_DIR_SIZE / 2}.txt"))
    val stats = measure("getLength(in $LARGE_DIR_SIZE-entry dir)") { fm.getLength(file) }

    if (pathIds) {
      assertBudget(stats, maxTotal = 1, maxChildRows = 0)
    } else {
      assertBudget(stats, maxChildQueries = 2)
    }
  }

  @Test
  fun repeatedLookups_inLargeDirectory_benchmark() {
    for (i in 0 until LARGE_DIR_SIZE) {
      env.createOnDisk("big/file_$i.txt")
    }

    val stats = measure("100x exists(in $LARGE_DIR_SIZE-entry dir)") {
      for (i in 0 until 100) {
        assertTrue(fm.exists(env.baseDir.clone(segments("big/file_${i * 7}.txt"))))
      }
    }

    if (pathIds) {
      assertBudget(stats, maxTotal = 100, maxChildRows = 0)
    } else {
      assertBudget(stats, maxChildQueries = 200)
    }
  }

  @Test
  fun existsIsFileThenRead() {
    env.createOnDisk("dir/file.txt", "content")
    val file = env.baseDir.clone(segments("dir/file.txt"))

    val stats = measure("exists + isFile + read") {
      assertTrue(fm.exists(file))
      assertTrue(fm.isFile(file))
      env.read(file)
    }

    if (pathIds) {
      // 3 lookups + 1 openDocument
      assertBudget(stats, maxTotal = 4, maxChildQueries = 0)
    } else {
      assertBudget(stats, maxChildQueries = 6)
    }
  }

  @Test
  fun delete() {
    env.createOnDisk("dir/file.txt")
    val file = env.baseDir.clone(segments("dir/file.txt"))

    val stats = measure("delete") { fm.deleteOrError(file).getOrThrow() }

    if (pathIds) {
      // 1 lookup + 1 deleteDocument
      assertBudget(stats, maxTotal = 2, maxChildQueries = 0)
    } else {
      assertBudget(stats, maxChildQueries = 2)
    }
  }

  @Test
  fun fromUri_thenBasicProperties() {
    val stats = measure("fromUri + isDirectory + getName") {
      val dir = fm.fromUriOrError(env.treeUri()).getOrThrow()
      assertTrue(fm.isDirectory(dir))
      fm.getNameOrError(dir).getOrThrow()
    }

    assertBudget(stats, maxTotal = 1)
  }

  @Test
  fun fromUri_ofFile() {
    env.createOnDisk("dir/file.txt", "content")
    val created = fm.flattenSegmentsOrError(env.baseDir.clone(segments("dir/file.txt"))).getOrThrow()!!
    val uri = Uri.parse(created.getFullPath())
    env.resetStats()

    val stats = measure("fromUri(file) + isFile + getName + getLength") {
      val file = fm.fromUriOrError(uri).getOrThrow()
      assertTrue(fm.isFile(file))
      fm.getNameOrError(file).getOrThrow()
      fm.getLength(file)
    }

    // fromUri preloads everything in one query; getLength must be fresh, so it may cost one more
    assertBudget(stats, maxTotal = 2)
  }

  @Test
  fun copyDirectoryIntoSaf() {
    val rawEnv = TestEnvironment(Backend.RawFiles)
    for (d in 0 until 3) {
      for (f in 0 until COPY_FILES_PER_DIR) {
        rawEnv.createOnDisk("src/d$d/d$d$d/file_$f.txt", "$d/$f")
      }
    }

    val source = rawEnv.baseDir.clone(segments("src"))
    val dest = fm.createOrError(env.baseDir, segments("dest")).getOrThrow()
    env.resetStats()

    val entries = 3 * (2 + COPY_FILES_PER_DIR)
    val stats = measure("copyDirectoryWithContent($entries entries into SAF)") {
      fm.copyDirectoryWithContentOrError(source, dest, recursively = true).getOrThrow()
    }

    // Unavoidable per entry: createDocument, plus openDocument for files. Path resolution must
    // not re-walk the destination tree from the root for every file.
    if (pathIds) {
      assertBudget(stats, maxTotal = 3 * entries, maxChildRows = 0)
    } else {
      assertBudget(stats, maxTotal = 3 * entries, maxChildRows = 4 * entries)
    }
  }

  @Test
  fun areTheSame_ofDifferentPaths_doesNotQuery() {
    env.createOnDisk("a/file.txt")
    env.createOnDisk("b/file.txt")
    val a = env.baseDir.clone(segments("a"))
    val b = env.baseDir.clone(segments("b"))

    val stats = measure("areTheSame(different dirs)") { assertFalse(fm.areTheSame(a, b)) }
    assertBudget(stats, maxTotal = 0)
  }

  @Test
  fun openStreams_benchmark() {
    for (i in 0 until STREAM_FILES) {
      env.createOnDisk("dir/file_$i.txt", "content")
    }

    // Already resolved files, so only the stream opening itself is measured
    val files = fm.listFilesOrError(env.baseDir.clone(segments("dir"))).getOrThrow()

    val stats = measure("read + write $STREAM_FILES resolved files") {
      for (file in files) {
        env.read(file)
        env.write(file, "new content")
      }
    }

    // Just the openDocument calls: the type comes from the listing, existence and permissions are
    // checked by opening
    assertBudget(stats, maxTotal = 2 * STREAM_FILES)
  }

  private fun measure(name: String, block: () -> Unit): FileBackedDocumentsProvider.Stats {
    env.resetStats()

    val start = SystemClock.elapsedRealtimeNanos()
    block()
    val tookMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0

    val stats = env.stats()
    Log.i(BENCH_TAG, "[$backend] $name: ${"%.1f".format(tookMs)} ms, $stats")
    return stats
  }

  private fun assertBudget(
    stats: FileBackedDocumentsProvider.Stats,
    maxTotal: Int? = null,
    maxChildQueries: Int? = null,
    maxChildRows: Int? = null
  ) {
    val problems = mutableListOf<String>()
    if (maxTotal != null && stats.totalCalls() > maxTotal) {
      problems += "total calls ${stats.totalCalls()} > $maxTotal"
    }
    if (maxChildQueries != null && stats.queryChildDocuments.get() > maxChildQueries) {
      problems += "child queries ${stats.queryChildDocuments.get()} > $maxChildQueries"
    }
    if (maxChildRows != null && stats.childRowsReturned.get() > maxChildRows) {
      problems += "child rows ${stats.childRowsReturned.get()} > $maxChildRows"
    }

    assertTrue("Over IPC budget: ${problems.joinToString()} ($stats)", problems.isEmpty())
  }

  companion object {
    const val BENCH_TAG = "FSAF_BENCH"
    private const val LARGE_DIR_SIZE = 2000
    private const val COPY_FILES_PER_DIR = 20
    private const val STREAM_FILES = 200

    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
