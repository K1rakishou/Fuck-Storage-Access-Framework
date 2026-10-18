package com.github.k1rakishou.fsaf

import android.os.SystemClock
import android.util.Log
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf.manager.BaseFileManager
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Answers "are snapshots still worth it?" by running the same bulk workloads through a plain
 * FileManager and through a snapshot. Doesn't assert anything, results are logged under the
 * [PerformanceTest.BENCH_TAG] tag.
 * */
@RunWith(Parameterized::class)
class SnapshotBenchmarkTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  init {
    for (d in 0 until DIRS) {
      for (f in 0 until FILES_PER_DIR) {
        env.createOnDisk("dir_$d/file_$f.txt", "x".repeat(f % 10))
      }
    }
  }

  /** Workload A: look files up by path (exists + getLength + getName) */
  @Test
  fun lookupByPath() {
    val paths = (0 until LOOKUPS).map { i ->
      val d = i % DIRS
      val f = (i * 7) % FILES_PER_DIR
      env.baseDir.clone(DirectorySegment("dir_$d"), FileSegment("file_$f.txt"))
    }

    fun runLookups(manager: BaseFileManager): Int {
      var correct = 0
      for (path in paths) {
        if (manager.exists(path) && manager.getLength(path) >= 0 && manager.getNameOrError(path).getOrThrow().isNotEmpty()) {
          correct++
        }
      }

      return correct
    }

    val plain = measure { runLookups(fm) }
    log("A lookupByPath", "plain FileManager", plain, LOOKUPS)

    var snapshot: BaseFileManager? = null
    val creation = measure { snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow(); 0 }
    val lookups = measure { runLookups(snapshot!!) }
    log("A lookupByPath", "snapshot creation", creation, null)
    log("A lookupByPath", "snapshot lookups", lookups, LOOKUPS)
    log("A lookupByPath", "snapshot total", creation + lookups, LOOKUPS)
  }

  /** Workload B: list every directory and read length + lastModified of every file */
  @Test
  fun listThenInspectEverything() {
    fun runInspection(manager: BaseFileManager): Int {
      var correct = 0
      for (d in 0 until DIRS) {
        val dir = fm.flattenSegmentsOrError(env.baseDir.clone(DirectorySegment("dir_$d"))).getOrThrow()!!
        for (file in manager.listFilesOrError(dir).getOrThrow()) {
          if (manager.getLength(file) >= 0 && manager.lastModified(file) > 0) {
            correct++
          }
        }
      }

      return correct
    }

    val total = DIRS * FILES_PER_DIR

    val plain = measure { runInspection(fm) }
    log("B listThenInspect", "plain FileManager", plain, total)

    var snapshot: BaseFileManager? = null
    val creation = measure { snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow(); 0 }
    val inspection = measure { runInspection(snapshot!!) }
    log("B listThenInspect", "snapshot creation", creation, null)
    log("B listThenInspect", "snapshot inspection", inspection, total)
    log("B listThenInspect", "snapshot total", creation + inspection, total)
  }

  private class Result(val ms: Double, val calls: Int, val rows: Int, val correct: Int) {
    operator fun plus(other: Result) =
      Result(ms + other.ms, calls + other.calls, rows + other.rows, other.correct)
  }

  private fun measure(block: () -> Int): Result {
    env.resetStats()
    val start = SystemClock.elapsedRealtimeNanos()
    val correct = block()
    val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
    val stats = env.stats()
    return Result(ms, stats.totalCalls(), stats.childRowsReturned.get(), correct)
  }

  private fun log(workload: String, variant: String, result: Result, expected: Int?) {
    val correctness = if (expected == null) "" else ", correct ${result.correct}/$expected"
    Log.i(
      PerformanceTest.BENCH_TAG,
      "[$backend] $workload | $variant: ${"%.0f".format(result.ms)} ms, " +
        "${result.calls} calls, ${result.rows} rows$correctness"
    )
  }

  companion object {
    private const val DIRS = 5
    private const val FILES_PER_DIR = 400
    private const val LOOKUPS = 200

    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
