package com.github.k1rakishou.fsaf

import android.provider.DocumentsContract
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.ExternalFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * B21: equals()/hashCode() of SAF files compare the document (authority + document id), without
 * asking the provider. areTheSame() also resolves segments when the ids alone can't tell.
 * */
@RunWith(Parameterized::class)
class EqualityTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  @Test
  fun sameDocument_throughDifferentTrees_isEqual() {
    val sub = fm.createOrError(env.baseDir, segments("sub")).getOrThrow() as ExternalFile
    fm.createOrError(sub, segments("file.txt")).getOrThrow()

    // The same directory through the parent's tree and through its own tree
    val subDocId = DocumentsContract.getDocumentId(sub.getUri())
    val throughParentTree = fm.fromUriOrError(sub.getUri()).getOrThrow()
    val throughOwnTree = fm.fromUriOrError(DocumentsContract.buildTreeDocumentUri(backend.authority, subDocId)).getOrThrow()
    assertNotEquals(throughParentTree.getFullPath(), throughOwnTree.getFullPath())

    assertEquals(throughParentTree, throughOwnTree)
    assertEquals(throughParentTree.hashCode(), throughOwnTree.hashCode())
    assertEquals(1, hashSetOf(throughParentTree, throughOwnTree).size)
    assertTrue(fm.areTheSame(throughParentTree, throughOwnTree))

    // And files listed through them
    val listedA = fm.listFilesOrError(throughParentTree).getOrThrow().single()
    val listedB = fm.listFilesOrError(throughOwnTree).getOrThrow().single()
    assertEquals(listedA, listedB)
    assertTrue(fm.areTheSame(listedA, listedB))
  }

  @Test
  fun unflattenedFile_vsCreatedFile() {
    val created = fm.createOrError(env.baseDir, segments("a/b/file.txt")).getOrThrow()
    val unflattened = env.baseDir.clone(segments("a/b/file.txt"))

    if (backend == Backend.SafPathIds) {
      // The document id can be built from the names, so equals() knows without asking
      assertEquals(created, unflattened)
      assertEquals(created.hashCode(), unflattened.hashCode())
    } else {
      // Opaque ids: equals() can't know without asking the provider (documented)
      assertNotEquals(created, unflattened)
    }

    // areTheSame() asks when it has to
    assertTrue(fm.areTheSame(created, unflattened))
    assertTrue(fm.areTheSame(unflattened, created))
  }

  @Test
  fun differentFiles_areNotTheSame() {
    val a = fm.createOrError(env.baseDir, segments("dir/a.txt")).getOrThrow()
    val b = fm.createOrError(env.baseDir, segments("dir/b.txt")).getOrThrow()

    assertNotEquals(a, b)
    assertFalse(fm.areTheSame(a, b))
    assertFalse(fm.areTheSame(a, env.baseDir.clone(segments("dir/b.txt"))))
    assertFalse(fm.areTheSame(env.baseDir.clone(segments("dir")), a))
    // Neither exists: can't be resolved, so not the same
    assertFalse(fm.areTheSame(env.baseDir.clone(segments("x/1.txt")), env.baseDir.clone(segments("x/2.txt"))))
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
