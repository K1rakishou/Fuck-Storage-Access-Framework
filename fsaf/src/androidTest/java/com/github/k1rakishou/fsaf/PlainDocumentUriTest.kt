@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import android.provider.DocumentsContract
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * B28: a directory given as a plain document uri (content://authority/document/X, no tree part)
 * must work like one inside a tree.
 * */
@RunWith(Parameterized::class)
class PlainDocumentUriTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  private val dir = checkNotNull(fm.fromUri(DocumentsContract.buildDocumentUri(backend.authority, backend.treeDocId))) {
    "fromUri() of the plain document uri returned null"
  }

  @Test
  fun listAndFind() {
    env.createOnDisk("a/b/file.txt", "content")
    env.createOnDisk("top.txt", "top")

    assertEquals(listOf("a", "top.txt"), fm.listFiles(dir).map { file -> fm.getName(file) })

    val a = fm.findFile(dir, "a")
    assertNotNull(a)
    assertEquals(listOf("b"), fm.listFiles(a!!).map { file -> fm.getName(file) })

    val deep = dir.clone(segments("a/b/file.txt"))
    assertTrue(fm.exists(deep))
    assertEquals(7L, fm.getLength(deep))
    assertEquals("content", env.read(deep))
  }

  @Test
  fun createWriteDelete() {
    val created = fm.create(dir, segments("x/y/file.txt"))
    assertNotNull(created)
    env.write(created!!, "content")
    assertEquals("content", env.rootDir.resolve("x/y/file.txt").readText())

    // Again, must reuse what's there
    assertNotNull(fm.create(dir, segments("x/y/file.txt")))
    assertEquals(listOf("y"), env.rootDir.resolve("x").list()!!.toList())

    assertTrue(fm.delete(dir.clone(segments("x"))))
    assertFalse(env.rootDir.resolve("x").exists())
  }

  @Test
  fun snapshot() {
    env.createOnDisk("a/file.txt", "content")

    val snapshot = fm.createSnapshot(dir, includeSubDirs = true)
    assertTrue(snapshot.exists(dir.clone(segments("a/file.txt"))))
    assertEquals(7L, snapshot.getLength(dir.clone(segments("a/file.txt"))))
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
