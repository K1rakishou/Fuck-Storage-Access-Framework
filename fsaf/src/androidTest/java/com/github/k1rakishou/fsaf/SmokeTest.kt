@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Sanity checks that the test infrastructure itself works on every backend. */
@RunWith(Parameterized::class)
class SmokeTest(private val backend: Backend) {

  @Test
  fun baseDirExistsAndCanCreateFile() {
    val env = TestEnvironment(backend)
    val fm = env.fileManager

    assertTrue(fm.exists(env.baseDir))
    assertTrue(fm.isDirectory(env.baseDir))

    val file = fm.create(env.baseDir, segments("dir/file.txt"))!!
    env.write(file, "hello")

    assertEquals("hello", env.read(file))
    assertEquals("hello", env.rootDir.resolve("dir/file.txt").readText())
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
