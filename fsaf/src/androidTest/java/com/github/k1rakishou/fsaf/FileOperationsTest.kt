package com.github.k1rakishou.fsaf

import android.net.Uri
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.ExternalFile
import com.github.k1rakishou.fsaf.file.FileDescriptorMode
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf.manager.BaseFileManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Basic file operations that must behave the same on every [Backend]. Tests named after a
 * finding ID (see FINDINGS.md) reproduce that finding.
 * */
@RunWith(Parameterized::class)
class FileOperationsTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  @Test
  fun createNestedFile_propertiesAreCorrect() {
    val file = fm.createOrError(env.baseDir, segments("a/b/c/file.txt")).getOrThrow()
    env.write(file, "12345")

    // Unflattened path (root + segments) and the file returned by create() must agree
    val unflattened = env.baseDir.clone(segments("a/b/c/file.txt"))
    for (f in listOf(file, unflattened)) {
      assertTrue(fm.exists(f))
      assertTrue(fm.isFile(f))
      assertFalse(fm.isDirectory(f))
      assertEquals("file.txt", fm.getNameOrError(f).getOrThrow())
      assertEquals(5L, fm.getLength(f))
      assertTrue(fm.canRead(f))
      assertTrue(fm.canWrite(f))
    }

    val dir = env.baseDir.clone(segments("a/b"))
    assertTrue(fm.exists(dir))
    assertTrue(fm.isDirectory(dir))
    assertFalse(fm.isFile(dir))
    assertEquals("b", fm.getNameOrError(dir).getOrThrow())
  }

  @Test
  fun B25_create_withBaseDirThatHasSegments_createsInsideIt() {
    env.mkdirsOnDisk("a")
    val dirWithSegments = env.baseDir.clone(DirectorySegment("a"))

    val file = fm.createOrError(dirWithSegments, listOf(FileSegment("file.txt"))).getOrThrow()

    assertTrue("file must be created inside a/", env.rootDir.resolve("a/file.txt").exists())
    assertFalse(env.rootDir.resolve("file.txt").exists())
  }

  @Test
  fun B19_create_ofExistingFileWithoutSegments_returnsIt() {
    env.createOnDisk("file.txt", "content")
    val file = if (backend.isSaf) {
      fm.flattenSegmentsOrError(env.baseDir.clone(segments("file.txt"))).getOrThrow()!!
    } else {
      fm.fromRawFile(env.rootDir.resolve("file.txt"))
    }

    assertEquals(file, fm.getExternalOrRawManager(file).createOrError(file).getOrThrow())
    assertEquals("content", env.read(file))
  }

  private fun FileManager.getExternalOrRawManager(file: com.github.k1rakishou.fsaf.file.AbstractFile) =
    if (backend.isSaf) getExternalFileManager() else getRawFileManager()

  @Test
  fun createIsIdempotent() {
    val first = fm.createOrError(env.baseDir, segments("a/b/file.txt")).getOrThrow()
    val second = fm.createOrError(env.baseDir, segments("a/b/file.txt")).getOrThrow()

    assertEquals(first, second)
    assertEquals(listOf("file.txt"), env.rootDir.resolve("a/b").list()!!.toList())
  }

  @Test
  fun missingFile_doesNotExist() {
    val missing = env.baseDir.clone(segments("nope/missing.txt"))

    assertFalse(fm.exists(missing))
    assertFalse(fm.isFile(missing))
    assertFalse(fm.isDirectory(missing))
    assertTrue(fm.getInputStreamOrError(missing).exceptionOrNull() is FsafException.NotFound)
  }

  @Test
  fun writeThenRead_roundTrip() {
    val file = fm.createOrError(env.baseDir, segments("file.bin")).getOrThrow()
    val content = (0 until 100_000).joinToString(separator = ",")

    env.write(file, content)
    assertEquals(content, env.read(file))
  }

  @Test
  fun B3_overwriteWithShorterContent_truncatesFile() {
    val file = fm.createOrError(env.baseDir, segments("file.txt")).getOrThrow()
    env.write(file, "a much longer original content")
    env.write(file, "short")

    assertEquals("short", env.read(file))
    assertEquals(5L, env.rootDir.resolve("file.txt").length())
  }

  @Test
  fun B4_deleteListedFile_thenExistsReturnsFalse() {
    env.createOnDisk("file.txt", "content")

    val listed = fm.listFilesOrError(env.baseDir).getOrThrow().single()
    assertTrue(fm.exists(listed))

    fm.deleteOrError(listed).getOrThrow()
    assertFalse(env.rootDir.resolve("file.txt").exists())
    assertFalse(fm.exists(listed))
  }

  @Test
  fun B4_deleteFileFromUri_thenExistsReturnsFalse() {
    if (!backend.isSaf) {
      return
    }

    val created = fm.createOrError(env.baseDir, segments("file.txt")).getOrThrow()
    val fromUri = fm.fromUriOrError(Uri.parse(created.getFullPath())).getOrThrow()
    assertTrue(fm.exists(fromUri))

    fm.deleteOrError(fromUri).getOrThrow()
    assertFalse(fm.exists(fromUri))
  }

  @Test
  fun B4_listedFile_lengthIsFreshAfterWrite() {
    env.createOnDisk("file.txt", "1")
    val listed = fm.listFilesOrError(env.baseDir).getOrThrow().single()
    assertEquals(1L, fm.getLength(listed))

    env.write(listed, "1234567890")
    assertEquals(10L, fm.getLength(listed))
  }

  @Test
  fun B1_listFiles_largeMixedDirectory_directoriesFirst() {
    // Interleave dirs and files so a broken comparator has plenty of chances to misbehave
    for (i in 0 until 100) {
      if (i % 3 == 0) env.mkdirsOnDisk("dir_$i") else env.createOnDisk("file_$i.txt")
    }

    val listed = fm.listFilesOrError(env.baseDir).getOrThrow()
    assertEquals(100, listed.size)

    val isDir = listed.map { fm.isDirectory(it) }
    val firstFileIndex = isDir.indexOfFirst { !it }
    assertEquals(34, firstFileIndex)
    assertTrue("directories must come before files", isDir.drop(firstFileIndex).none { it })
  }

  @Test
  fun deleteContent_emptiesDirectory() {
    env.createOnDisk("a/b/file1.txt")
    env.createOnDisk("a/file2.txt")
    env.createOnDisk("file3.txt")

    fm.deleteContentOrError(env.baseDir).getOrThrow()
    assertTrue(env.rootDir.exists())
    assertEquals(0, env.rootDir.list()!!.size)
    assertTrue(fm.listFilesOrError(env.baseDir).getOrThrow().isEmpty())
  }

  @Test
  fun deleteDirectory_isRecursive() {
    env.createOnDisk("a/b/file1.txt")

    fm.deleteOrError(env.baseDir.clone(DirectorySegment("a"))).getOrThrow()
    assertFalse(env.rootDir.resolve("a").exists())
  }

  @Test
  fun findFile_findsFilesAndDirs() {
    env.createOnDisk("dir/inner.txt")

    val dir = fm.findFileOrError(env.baseDir, "dir").getOrThrow()
    assertNotNull(dir)
    assertTrue(fm.isDirectory(dir!!))

    val inner = fm.findFileOrError(dir, "inner.txt").getOrThrow()
    assertNotNull(inner)
    assertTrue(fm.isFile(inner!!))

    assertNull(fm.findFileOrError(env.baseDir, "missing.txt").getOrThrow())
  }

  @Test
  fun B10_findFile_prefersExactCaseMatch() {
    // The test providers and raw files live in app-private storage, which is case-sensitive
    env.createOnDisk("Foo.txt", "upper")
    env.createOnDisk("foo.txt", "lower")

    val found = fm.findFileOrError(env.baseDir, "foo.txt").getOrThrow()!!
    assertEquals("lower", env.read(found))

    val foundUpper = fm.findFileOrError(env.baseDir, "Foo.txt").getOrThrow()!!
    assertEquals("upper", env.read(foundUpper))
  }

  @Test
  fun B9_specialCharactersInNames_roundTrip() {
    val names = withoutFatInvalidOnPathIds(
      listOf("with space.txt", "hash#1.txt", "percent%41.txt", "question?.txt", "plus+amp&.txt")
    )

    for (name in names) {
      val file = env.fileManager.createOrError(
        env.baseDir,
        listOf(DirectorySegment("dir #1"), FileSegment(name))
      ).getOrThrow()

      env.write(file, name)

      val unflattened = env.baseDir.clone(DirectorySegment("dir #1"), FileSegment(name))
      assertTrue("exists failed for '$name'", env.fileManager.exists(unflattened))
      assertEquals(name, env.read(unflattened))
    }

    val listedNames = env.fileManager
      .listFilesOrError(env.baseDir.clone(DirectorySegment("dir #1"))).getOrThrow()
      .map { env.fileManager.getNameOrError(it).getOrThrow() }
      .toSet()

    assertEquals(names.toSet(), listedNames)
    assertEquals(names.toSet(), env.rootDir.resolve("dir #1").list()!!.toSet())
  }

  @Test
  fun B9_unflattenedUri_ofSpecialCharacters_isValidAndMatchesProviderUri() {
    if (!backend.isSaf) {
      return
    }

    for (name in withoutFatInvalidOnPathIds(listOf("hash#1.txt", "question?.txt", "percent%41.txt", "with space.txt"))) {
      val segments = listOf(DirectorySegment("dir #1"), FileSegment(name))
      val created = fm.createOrError(env.baseDir, segments).getOrThrow() as ExternalFile
      val unflattened = env.baseDir.clone(segments) as ExternalFile

      // '#' and '?' must not turn into a fragment or a query
      val uri = Uri.parse(unflattened.getFullPath())
      assertNull("fragment of $uri", uri.fragment)
      assertNull("query of $uri", uri.query)

      if (backend == Backend.SafPathIds) {
        // For path ids the segment form is the provider's real document uri, so they're equal
        assertEquals(created.getUri(), unflattened.getUri())
        assertEquals(created, unflattened)
        assertEquals(name, env.fileManager.getNameOrError(env.fileManager.fromUriOrError(uri).getOrThrow()).getOrThrow())
      }
    }
  }

  /** The path-id provider rejects FAT-invalid names like ExternalStorageProvider (B27) */
  private fun withoutFatInvalidOnPathIds(names: List<String>): List<String> {
    if (backend != Backend.SafPathIds) {
      return names
    }

    return names.filterNot { name -> name.contains('?') }
  }

  @Test
  fun B20_listedFile_isAFile() {
    env.createOnDisk("dir/sub/x.txt")
    env.createOnDisk("dir/file.txt", "content")
    val dir = env.baseDir.clone(segments("dir"))

    val managers = mutableListOf<BaseFileManager>(fm)
    if (backend.isSaf) {
      managers += fm.createSnapshotOrError(env.baseDir, includeSubDirs = true).getOrThrow()
    }

    for (manager in managers) {
      val listed = manager.listFilesOrError(dir).getOrThrow()
      val file = listed.single { manager.getNameOrError(it).getOrThrow() == "file.txt" }
      val sub = listed.single { manager.getNameOrError(it).getOrThrow() == "sub" }

      // Nothing can be appended to a file, and like java.io.File a file has no children
      assertThrows(IllegalStateException::class.java) { file.clone(FileSegment("x.txt")) }
      assertTrue(manager.listFilesOrError(file).getOrThrow().isEmpty())
      assertNull(manager.findFileOrError(file, "x.txt").getOrThrow())
      assertTrue(manager.isFile(file))

      // Listed directories still take segments
      assertTrue(manager.exists(sub.clone(FileSegment("x.txt"))))
    }

    assertEquals("content", env.read(fm.listFilesOrError(dir).getOrThrow().single { fm.getNameOrError(it).getOrThrow() == "file.txt" }))

    // Files from create() behave the same (listFiles/findFile used to throw for them)
    val created = fm.createOrError(env.baseDir, segments("dir/new.txt")).getOrThrow()
    assertThrows(IllegalStateException::class.java) { created.clone(FileSegment("x.txt")) }
    assertTrue(fm.listFilesOrError(created).getOrThrow().isEmpty())
    assertNull(fm.findFileOrError(created, "x.txt").getOrThrow())
  }

  @Test
  fun B11_listedFile_withoutWritePermission_cannotBeWritten() {
    if (!backend.isSaf) {
      return
    }

    env.createOnDisk("file.txt", "content")
    env.revokeWritePermission()

    val listed = fm.listFilesOrError(env.baseDir).getOrThrow().single()
    assertTrue(fm.canRead(listed))
    assertFalse(fm.canWrite(listed))
  }

  @Test
  fun B13_getLength_ofListedDirectory_doesNotThrow() {
    env.mkdirsOnDisk("dir")
    val listed = fm.listFilesOrError(env.baseDir).getOrThrow().single()

    // Value is unspecified for directories (like java.io.File), it just must not crash
    fm.getLength(listed)
  }

  @Test
  fun B2_withFileDescriptor_writeTruncate_truncates() {
    val file = fm.createOrError(env.baseDir, segments("file.txt")).getOrThrow()
    env.write(file, "hello world")

    fm.withFileDescriptorOrError(file, FileDescriptorMode.WriteTruncate) { fd ->
      FileOutputStream(fd).write("hi".toByteArray())
    }.getOrThrow()

    assertEquals("hi", env.read(file))
  }

  @Test
  fun B7_getParcelFileDescriptor_ofUnflattenedFile_opensThatFile() {
    env.createOnDisk("dir/file.txt", "abc")
    val unflattened = env.baseDir.clone(segments("dir/file.txt"))

    val pfd = fm.getParcelFileDescriptorOrError(unflattened, FileDescriptorMode.Read).getOrThrow()
    val content = pfd.use { FileInputStream(it.fileDescriptor).readBytes().decodeToString() }

    assertEquals("abc", content)
  }

  @Test
  fun B8_withFileDescriptor_funcReturningNull_returnsNull() {
    val file = fm.createOrError(env.baseDir, segments("file.txt")).getOrThrow()

    val result: String? = fm.withFileDescriptorOrError(file, FileDescriptorMode.Read) { null }.getOrThrow()
    assertNull(result)
  }

  @Test
  fun traverseDirectory_visitsEverything() {
    env.createOnDisk("a/b/c/file1.txt")
    env.createOnDisk("a/file2.txt")
    env.createOnDisk("file3.txt")
    env.mkdirsOnDisk("empty")

    val files = mutableListOf<String>()
    fm.traverseDirectory(env.baseDir, true, TraverseMode.OnlyFiles) { files += fm.getNameOrError(it).getOrThrow() }
    assertEquals(setOf("file1.txt", "file2.txt", "file3.txt"), files.toSet())

    val dirs = mutableListOf<String>()
    fm.traverseDirectory(env.baseDir, true, TraverseMode.OnlyDirs) { dirs += fm.getNameOrError(it).getOrThrow() }
    assertEquals(setOf("a", "b", "c", "empty"), dirs.toSet())

    val topLevel = mutableListOf<String>()
    fm.traverseDirectory(env.baseDir, false, TraverseMode.Both) { topLevel += fm.getNameOrError(it).getOrThrow() }
    assertEquals(setOf("a", "file3.txt", "empty"), topLevel.toSet())
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = Backend.entries.toList()
  }
}
