@file:Suppress("DEPRECATION")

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
 * replace spaces with '_' because of B9 (see FINDINGS.md); that replacement has been removed.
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
    val created = fm.create(env.baseDir, listOf(dirSegment, fileSegment))
    assertNotNull(created)
    env.write(created!!, "content")

    // On disk with the exact names, no replacement
    assertEquals("content", env.rootDir.resolve("${dirSegment.name}/${fileSegment.name}").readText())

    for (file in listOf(created, unflattened(), fm.flattenSegments(unflattened())!!)) {
      assertTrue(fm.exists(file))
      assertTrue(fm.isFile(file))
      assertEquals(7L, fm.getLength(file))
      assertEquals(fileSegment.name, fm.getName(file))
      assertEquals("content", env.read(file))
    }

    val dir = env.baseDir.clone(dirSegment)
    assertTrue(fm.isDirectory(dir))
    assertEquals(dirSegment.name, fm.getName(dir))
  }

  @Test
  fun findAndList() {
    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    val dir = fm.findFile(env.baseDir, dirSegment.name)
    assertNotNull(dir)

    val file = fm.findFile(dir!!, fileSegment.name)
    assertNotNull(file)
    assertEquals("content", env.read(file!!))

    assertEquals(listOf(dirSegment.name), fm.listFiles(env.baseDir).map { fm.getName(it) })
    assertEquals(listOf(fileSegment.name), fm.listFiles(dir).map { fm.getName(it) })
  }

  @Test
  fun delete() {
    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    assertTrue(fm.delete(unflattened()))
    assertFalse(fm.exists(unflattened()))
    assertFalse(env.rootDir.resolve("${dirSegment.name}/${fileSegment.name}").exists())

    assertTrue(fm.delete(env.baseDir.clone(dirSegment)))
    assertFalse(env.rootDir.resolve(dirSegment.name).exists())
  }

  @Test
  fun snapshot() {
    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)
    assertTrue(snapshot.exists(unflattened()))
    assertEquals(7L, snapshot.getLength(unflattened()))
    assertEquals(fileSegment.name, snapshot.getName(unflattened()))

    val created = snapshot.create(env.baseDir, listOf(dirSegment, FileSegment("another one.txt")))
    assertNotNull(created)
    assertTrue(snapshot.exists(env.baseDir.clone(dirSegment, FileSegment("another one.txt"))))
  }

  @Test
  fun copyIntoEveryBackend() {
    env.createOnDisk("src/${dirSegment.name}/${fileSegment.name}", "content")
    val source = env.baseDir.clone(DirectorySegment("src"))

    for (destBackend in Backend.entries) {
      val destEnv = if (destBackend == backend) env else TestEnvironment(destBackend)
      val dest = destEnv.fileManager.create(destEnv.baseDir, listOf(DirectorySegment("dest from $backend")))!!

      assertTrue("$backend -> $destBackend", fm.copyDirectoryWithContent(source, dest, recursively = true))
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

    val created = fm.create(env.baseDir, listOf(dirSegment, fileSegment))!!
    env.write(created, "content")

    // A resolved file's full path is the provider's real (properly encoded) document uri
    val fromResolved = fm.fromUri(Uri.parse(created.getFullPath()))
    assertNotNull("fromUri(created) path = ${created.getFullPath()}", fromResolved)
    assertEquals("content", env.read(fromResolved!!))
  }

  @Test
  fun fromUri_ofUnflattenedFullPath() {
    if (backend != Backend.SafPathIds) {
      // For opaque ids the segment form of the uri can never be a real document uri (B21)
      return
    }

    env.createOnDisk("${dirSegment.name}/${fileSegment.name}", "content")

    // An unflattened file's full path is built by appending raw names to the root uri (B9)
    val path = unflattened().getFullPath()
    val fromUnflattened = fm.fromUri(Uri.parse(path))
    assertNotNull("fromUri(unflattened) path = $path", fromUnflattened)
    assertEquals("content", env.read(fromUnflattened!!))
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
