package com.github.k1rakishou.fsaf

import android.net.Uri
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Names with spaces (leading, trailing, repeated) must work for every operation. FSAF used to
 * replace spaces with '_' to work around names not being encoded in uris, which has since been
 * fixed, so spaces are kept as they are.
 * */
@RunWith(Parameterized::class)
class SpacesInNamesTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  private val dirSegment = DirectorySegment("dir with  spaces ")
  private val fileSegment = FileSegment(" file with spaces.txt")

  private fun unflattened(): AbstractFile = env.baseDir.clone(dirSegment, fileSegment)

  @Test
  fun createWriteRead() {
    val created = fm.createOrError(env.baseDir, listOf(dirSegment, fileSegment)).getOrThrow()
    env.write(created, "content")

    // On disk with the exact names, no replacement
    assertEquals("content", env.rootDir.resolve("${dirSegment.name}/${fileSegment.name}").readText())

    for (file in listOf(created, unflattened(), fm.flattenSegmentsOrError(unflattened()).getOrThrow()!!)) {
      assertTrue(fm.exists(file))
      assertTrue(fm.isFile(file))
      assertEquals(7L, fm.getLength(file))
      assertEquals(fileSegment.name, fm.getNameOrError(file).getOrThrow())
      assertEquals("content", env.read(file))
    }

    val dir = env.baseDir.clone(dirSegment)
    assertTrue(fm.isDirectory(dir))
    assertEquals(dirSegment.name, fm.getNameOrError(dir).getOrThrow())
  }

  @Test
  fun findAndList() {
    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    val dir = fm.findFileOrError(env.baseDir, dirSegment.name).getOrThrow()
    assertNotNull(dir)

    val file = fm.findFileOrError(dir!!, fileSegment.name).getOrThrow()
    assertNotNull(file)
    assertEquals("content", env.read(file!!))

    assertEquals(listOf(dirSegment.name), fm.listFilesOrError(env.baseDir).getOrThrow().map { fm.getNameOrError(it).getOrThrow() })
    assertEquals(listOf(fileSegment.name), fm.listFilesOrError(dir).getOrThrow().map { fm.getNameOrError(it).getOrThrow() })
  }

  @Test
  fun delete() {
    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    fm.deleteOrError(unflattened()).getOrThrow()
    assertFalse(fm.exists(unflattened()))
    assertFalse(env.rootDir.resolve("${dirSegment.name}/${fileSegment.name}").exists())

    fm.deleteOrError(env.baseDir.clone(dirSegment)).getOrThrow()
    assertFalse(env.rootDir.resolve(dirSegment.name).exists())
  }

  @Test
  fun snapshot() {
    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    val snapshot = fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()
    assertTrue(snapshot.exists(unflattened()))
    assertEquals(7L, snapshot.getLength(unflattened()))
    assertEquals(fileSegment.name, snapshot.getNameOrError(unflattened()).getOrThrow())

    val created = snapshot.createOrError(env.baseDir, listOf(dirSegment, FileSegment("another one.txt"))).getOrThrow()
    assertTrue(snapshot.exists(env.baseDir.clone(dirSegment, FileSegment("another one.txt"))))
  }

  @Test
  fun copyIntoEveryBackend() {
    env.createOnDisk("src/${dirSegment.name}/${fileSegment.name}", "content")
    val source = env.baseDir.clone(DirectorySegment("src"))

    for (destBackend in Backend.entries) {
      val destEnv = if (destBackend == backend) env else TestEnvironment(destBackend)
      val dest = destEnv.fileManager.createOrError(destEnv.baseDir, listOf(DirectorySegment("dest from $backend"))).getOrThrow()

      fm.copyDirectoryWithContentOrError(source, dest, recursively = true).getOrThrow()
      assertEquals(
        "$backend -> $destBackend",
        "content",
        destEnv.rootDir.resolve("dest from $backend/${dirSegment.name}/${fileSegment.name}").readText()
      )
    }
  }

  @Test
  fun fromUri_ofFullPath() {
    if (!backend.isSaf) {
      return
    }

    val created = fm.createOrError(env.baseDir, listOf(dirSegment, fileSegment)).getOrThrow()
    env.write(created, "content")

    // A resolved file's full path is the provider's real (properly encoded) document uri
    val fromResolved = fm.fromUriOrError(Uri.parse(created.getFullPath())).getOrThrow()
    assertEquals("content", env.read(fromResolved))
  }

  @Test
  fun fromUri_ofUnflattenedFullPath() {
    if (backend != Backend.SafPathIds) {
      // For opaque ids the segment form of the uri can never be a real document uri
      return
    }

    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    // An unflattened file's full path is built by appending the (encoded) names to the root uri
    val path = unflattened().getFullPath()
    val fromUnflattened = fm.fromUriOrError(Uri.parse(path)).getOrThrow()
    assertEquals("content", env.read(fromUnflattened))
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
