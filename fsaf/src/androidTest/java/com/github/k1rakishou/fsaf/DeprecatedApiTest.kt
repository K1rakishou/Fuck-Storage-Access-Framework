@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileDescriptorMode
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * The deprecated nullable/Boolean functions are kept for one major version as wrappers around the
 * `...OrError()` ones. They must keep behaving like they used to.
 * */
@RunWith(Parameterized::class)
class DeprecatedApiTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  @Test
  fun successfulCalls() {
    val file = fm.create(env.baseDir, DirectorySegment("dir"), FileSegment("file.txt"))
    assertNotNull(file)
    assertNotNull(fm.createDir(env.baseDir, "dir2"))
    assertNotNull(fm.createFile(env.baseDir, "file2.txt"))
    assertNotNull(fm.createUnsafe(env.baseDir, "dir3/file3.txt"))

    fm.getOutputStream(file!!)!!.use { it.write("content".toByteArray()) }
    assertEquals("content", fm.getInputStream(file)!!.use { it.readBytes().decodeToString() })
    assertEquals("file.txt", fm.getName(file))
    assertEquals(true, fm.withFileDescriptor(file, FileDescriptorMode.Read) { fd -> fd.valid() })
    fm.getParcelFileDescriptor(file, FileDescriptorMode.Read)!!.close()

    val dir = env.baseDir.clone(segments("dir"))
    assertNotNull(fm.flattenSegments(dir))
    assertNotNull(fm.findFile(dir, "file.txt"))
    assertEquals(listOf("file.txt"), fm.listFiles(dir).map { fm.getName(it) })

    val dest = fm.create(env.baseDir, DirectorySegment("dest"))!!
    assertTrue(fm.copyDirectoryWithContent(dir, dest, recursively = true))
    assertTrue(fm.copyFileContents(file, fm.create(env.baseDir, FileSegment("copy.txt"))!!))
    assertEquals("content", env.rootDir.resolve("copy.txt").readText())

    if (backend.isSaf) {
      assertNotNull(fm.fromUri(env.treeUri()))
      assertTrue(fm.createSnapshot(env.baseDir, includeSubDirs = true).exists(file))
    }

    assertTrue(fm.deleteContent(dest))
    assertTrue(fm.delete(dest))
  }

  @Test
  fun failuresBecomeNullOrFalse() {
    val missing = env.baseDir.clone(segments("missing/file.txt"))
    val missingDir = env.baseDir.clone(segments("missing"))

    assertNull(fm.getInputStream(missing))
    assertNull(fm.getOutputStream(missing))
    assertNull(fm.getParcelFileDescriptor(missing, FileDescriptorMode.Read))
    assertNull(fm.withFileDescriptor(missing, FileDescriptorMode.Read) { 1 })
    assertNull(fm.flattenSegments(missing))
    assertNull(fm.findFile(missingDir, "file.txt"))
    // Listing a missing directory used to return nothing
    assertTrue(fm.listFiles(missingDir).isEmpty())
    // Deleting something that doesn't exist counts as success, deleting its contents doesn't
    assertTrue(fm.delete(missing))
    assertFalse(fm.deleteContent(missingDir))
    assertFalse(fm.copyFileContents(missing, missing))
    assertFalse(fm.copyDirectoryWithContent(missingDir, env.baseDir, recursively = true))

    // A file in the way
    env.createOnDisk("file.txt")
    assertNull(fm.create(env.baseDir, segments("file.txt/inner.txt")))
  }

  @Test
  fun invalidNamesAreThrown() {
    if (backend != Backend.SafPathIds) {
      return
    }

    val env = TestEnvironment(backend, BadPathSymbolResolutionStrategy.ThrowAnException)
    val fm = env.fileManager
    assertThrows(FsafException.InvalidFileName::class.java) { fm.create(env.baseDir, segments("a:b.txt")) }
    assertThrows(FsafException.InvalidFileName::class.java) { fm.createFile(env.baseDir, "a:b.txt") }
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
