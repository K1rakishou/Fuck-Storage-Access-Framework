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

  private val dir = fm.fromUriOrError(DocumentsContract.buildDocumentUri(backend.authority, backend.treeDocId)).getOrThrow()

  @Test
  fun listAndFind() {
    env.createOnDisk("a/b/file.txt", "content")
    env.createOnDisk("top.txt", "top")

    assertEquals(listOf("a", "top.txt"), fm.listFilesOrError(dir).getOrThrow().map { file -> fm.getNameOrError(file).getOrThrow() })

    val a = fm.findFileOrError(dir, "a").getOrThrow()
    assertNotNull(a)
    assertEquals(listOf("b"), fm.listFilesOrError(a!!).getOrThrow().map { file -> fm.getNameOrError(file).getOrThrow() })

    val deep = dir.clone(segments("a/b/file.txt"))
    assertTrue(fm.exists(deep))
    assertEquals(7L, fm.getLength(deep))
    assertEquals("content", env.read(deep))
  }

  @Test
  fun createWriteDelete() {
    val created = fm.createOrError(dir, segments("x/y/file.txt")).getOrThrow()
    env.write(created, "content")
    assertEquals("content", env.rootDir.resolve("x/y/file.txt").readText())

    // Again, must reuse what's there
    fm.createOrError(dir, segments("x/y/file.txt")).getOrThrow()
    assertEquals(listOf("y"), env.rootDir.resolve("x").list()!!.toList())

    fm.deleteOrError(dir.clone(segments("x"))).getOrThrow()
    assertFalse(env.rootDir.resolve("x").exists())
  }

  @Test
  fun snapshot() {
    env.createOnDisk("a/file.txt", "content")

    val snapshot = fm.createSnapshotOrError(dir, includeSubDirs = true).getOrThrow()
    assertTrue(snapshot.exists(dir.clone(segments("a/file.txt"))))
    assertEquals(7L, snapshot.getLength(dir.clone(segments("a/file.txt"))))
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
