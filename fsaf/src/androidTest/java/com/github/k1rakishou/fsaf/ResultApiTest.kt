package com.github.k1rakishou.fsaf

import android.net.Uri
import android.provider.DocumentsContract
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileDescriptorMode
import com.github.k1rakishou.fsaf.file.FileSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.reflect.KClass

/**
 * The `...OrError()` API (A1): every failure is an [FsafException] that says why.
 * */
@RunWith(Parameterized::class)
class ResultApiTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  private fun assertFailure(expected: KClass<out FsafException>, result: Result<*>) {
    val error = result.exceptionOrNull()
    assertTrue("expected ${expected.simpleName}, got ${error ?: "success: ${result.getOrNull()}"}", expected.isInstance(error))
  }

  @Test
  fun create() {
    val file = fm.createOrError(env.baseDir, segments("a/b/file.txt")).getOrThrow()
    assertTrue(fm.isFile(file))
    // Existing files are reused
    assertEquals(file, fm.createOrError(env.baseDir, segments("a/b/file.txt")).getOrThrow())

    // Something on the way is a file
    assertFailure(FsafException.NotADirectory::class, fm.createOrError(env.baseDir, segments("a/b/file.txt/c.txt")))
    // Appending to a file
    assertFailure(FsafException.NotADirectory::class, fm.createOrError(file, listOf(FileSegment("c.txt"))))
    // The last segment exists as the other type
    assertFailure(FsafException.NotAFile::class, fm.createOrError(env.baseDir, listOf(FileSegment("a"))))
    assertFailure(FsafException.NotADirectory::class, fm.createOrError(env.baseDir, segments("a/b/file.txt").dropLast(1) + DirectorySegment("file.txt")))
  }

  @Test
  fun streams() {
    val missing = env.baseDir.clone(segments("missing.txt"))
    assertFailure(FsafException.NotFound::class, fm.getInputStreamOrError(missing))
    assertFailure(FsafException.NotFound::class, fm.getOutputStreamOrError(missing))
    assertFailure(FsafException.NotFound::class, fm.getParcelFileDescriptorOrError(missing, FileDescriptorMode.Read))

    env.mkdirsOnDisk("dir")
    val dir = env.baseDir.clone(segments("dir"))
    assertFailure(FsafException.NotAFile::class, fm.getInputStreamOrError(dir))
    assertFailure(FsafException.NotAFile::class, fm.getOutputStreamOrError(dir))
    assertFailure(FsafException.NotAFile::class, fm.withFileDescriptorOrError(dir, FileDescriptorMode.Read) { 1 })

    env.createOnDisk("file.txt", "content")
    val file = env.baseDir.clone(segments("file.txt"))
    assertEquals("content", fm.getInputStreamOrError(file).getOrThrow().use { it.readBytes().decodeToString() })
    assertEquals(true, fm.withFileDescriptorOrError(file, FileDescriptorMode.Read) { fd -> fd.valid() }.getOrThrow())

    // Exceptions thrown by the callback are the caller's
    assertThrows(IllegalStateException::class.java) {
      fm.withFileDescriptorOrError(file, FileDescriptorMode.Read) { error("from the callback") }
    }
  }

  @Test
  fun noPermission() {
    env.createOnDisk("file.txt", "content")
    val file = env.baseDir.clone(segments("file.txt"))

    if (backend.isSaf) {
      env.revokeWritePermission()
    } else {
      check(env.rootDir.resolve("file.txt").setWritable(false, false))
    }

    assertFailure(FsafException.NoPermission::class, fm.getOutputStreamOrError(file))
    // Reading still works
    assertEquals("content", fm.getInputStreamOrError(file).getOrThrow().use { it.readBytes().decodeToString() })
  }

  @Test
  fun delete() {
    // Already gone counts as deleted
    assertTrue(fm.deleteOrError(env.baseDir.clone(segments("missing"))).isSuccess)

    env.createOnDisk("dir/file.txt")
    assertFailure(FsafException.NotADirectory::class, fm.deleteContentOrError(env.baseDir.clone(segments("dir/file.txt"))))
    assertFailure(FsafException.NotFound::class, fm.deleteContentOrError(env.baseDir.clone(segments("missing"))))

    assertTrue(fm.deleteContentOrError(env.baseDir.clone(segments("dir"))).isSuccess)
    assertTrue(env.rootDir.resolve("dir").list()!!.isEmpty())
    assertTrue(fm.deleteOrError(env.baseDir.clone(segments("dir"))).isSuccess)
    assertTrue(!env.rootDir.resolve("dir").exists())
  }

  @Test
  fun lookups() {
    env.createOnDisk("dir/file.txt")

    // Not found is a normal answer for lookups: success with null
    assertNull(fm.findFileOrError(env.baseDir, "missing").getOrThrow())
    assertNull(fm.flattenSegmentsOrError(env.baseDir.clone(segments("missing/file.txt"))).getOrThrow())
    assertEquals("file.txt", fm.getNameOrError(fm.findFileOrError(env.baseDir.clone(segments("dir")), "file.txt").getOrThrow()!!).getOrThrow())

    // ...but not for listing or naming something that doesn't exist
    assertFailure(FsafException.NotFound::class, fm.listFilesOrError(env.baseDir.clone(segments("missing"))))
    if (backend.isSaf) {
      // The name of a directory segment comes from the provider (raw files know their name, like
      // java.io.File.getName())
      assertFailure(FsafException.NotFound::class, fm.getNameOrError(env.baseDir.clone(segments("missing"))))
    }

    // A file has no children (like java.io.File)
    assertEquals(emptyList<Any>(), fm.listFilesOrError(env.baseDir.clone(segments("dir/file.txt"))).getOrThrow())
    assertEquals(listOf("file.txt"), fm.listFilesOrError(env.baseDir.clone(segments("dir"))).getOrThrow().map { fm.getNameOrError(it).getOrThrow() })
  }

  @Test
  fun snapshot() {
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("dir/file.txt", "content")
    val snapshot = fm.createSnapshot(env.baseDir, includeSubDirs = true)

    assertFailure(FsafException.NotFound::class, snapshot.getInputStreamOrError(env.baseDir.clone(segments("missing.txt"))))
    assertFailure(FsafException.NotAFile::class, snapshot.getInputStreamOrError(env.baseDir.clone(segments("dir"))))
    assertFailure(FsafException.NotFound::class, snapshot.listFilesOrError(env.baseDir.clone(segments("missing"))))
    assertFailure(FsafException.NotADirectory::class, snapshot.deleteContentOrError(env.baseDir.clone(segments("dir/file.txt"))))
    assertEquals("content", snapshot.getInputStreamOrError(env.baseDir.clone(segments("dir/file.txt"))).getOrThrow().use { it.readBytes().decodeToString() })
  }

  @Test
  fun copy() {
    env.createOnDisk("src/a/file.txt", "content")
    val source = env.baseDir.clone(segments("src"))

    assertFailure(FsafException.NotFound::class, fm.copyDirectoryWithContentOrError(env.baseDir.clone(segments("missing")), env.baseDir, true))
    assertFailure(FsafException.NotADirectory::class, fm.copyDirectoryWithContentOrError(source, env.baseDir.clone(segments("src/a/file.txt")), true))
    assertFailure(FsafException.NotFound::class, fm.copyFileContentsOrError(env.baseDir.clone(segments("missing.txt")), env.baseDir.clone(segments("src/a/file.txt"))))

    val dest = fm.createOrError(env.baseDir, segments("dest")).getOrThrow()
    assertTrue(fm.copyDirectoryWithContentOrError(source, dest, true).isSuccess)
    assertEquals("content", env.rootDir.resolve("dest/a/file.txt").readText())
  }

  @Test
  fun fromUri() {
    if (!backend.isSaf) {
      return
    }

    val missing = DocumentsContract.buildDocumentUriUsingTree(env.treeUri(), backend.treeDocId + "/missing")
    if (backend == Backend.SafPathIds) {
      assertFailure(FsafException.NotFound::class, fm.fromUriOrError(missing))
    }

    assertFailure(FsafException.NotFound::class, fm.fromUriOrError(Uri.parse("content://${backend.authority}/tree/nope/document/nope")))
    assertTrue(fm.fromUriOrError(env.treeUri()).isSuccess)
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
