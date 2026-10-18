package com.github.k1rakishou.fsaf_test_app.tests

import com.github.k1rakishou.fsaf.FileManager
import com.github.k1rakishou.fsaf.TraverseMode
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf.file.Segment
import com.github.k1rakishou.fsaf_test_app.TestBaseDirectory
import com.github.k1rakishou.fsaf_test_app.extensions.splitIntoSegments
import kotlin.system.measureTimeMillis

class SimpleTest(
  tag: String
) : BaseTest(tag) {

  fun runTests(fileManager: FileManager, baseDir: AbstractFile) {
    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        test1(fileManager, baseDir)
      }

      log("test1 took ${time}ms")
    }

    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        test2(fileManager, baseDir)
      }

      log("test2 took ${time}ms")
    }

    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        test3(fileManager, baseDir)
      }

      log("test3 took ${time}ms")
    }

    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        basicFileTests(fileManager, baseDir)
      }

      log("basicFileTests took ${time}ms")
    }

    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        unusualFileNamesTest(fileManager, baseDir)
      }

      log("unusualFileNamesTest took ${time}ms")
    }

    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        listFilesOrderingTest(fileManager, baseDir)
      }

      log("listFilesOrderingTest took ${time}ms")
    }
  }

  private fun listFilesOrderingTest(fileManager: FileManager, baseDir: AbstractFile) {
    fileManager.createOrError(baseDir, DirectorySegment("1")).getOrThrow().also { dir1 ->
      fileManager.createOrError(dir1, FileSegment("1.txt")).getOrThrow()
      fileManager.createOrError(dir1, FileSegment("156.txt")).getOrThrow()
      fileManager.createOrError(dir1, FileSegment("10.txt")).getOrThrow()

      fileManager.createOrError(dir1, DirectorySegment("234")).getOrThrow().also { dir2 ->
        fileManager.createOrError(dir2, FileSegment("2.txt")).getOrThrow()
        fileManager.createOrError(dir2, FileSegment("256.txt")).getOrThrow()
        fileManager.createOrError(dir2, FileSegment("20.txt")).getOrThrow()

        fileManager.createOrError(dir2, DirectorySegment("333444")).getOrThrow().also { dir3 ->
          fileManager.createOrError(dir3, FileSegment("2_1_3.txt")).getOrThrow()

          fileManager.createOrError(dir3, DirectorySegment("555666")).getOrThrow().also { dir4 ->
            fileManager.createOrError(dir4, FileSegment("innermost.txt")).getOrThrow()
          }
        }
      }

      fileManager.createOrError(dir1, DirectorySegment("4562")).getOrThrow().also { dir2 ->
        fileManager.createOrError(dir2, FileSegment("2.txt")).getOrThrow()
        fileManager.createOrError(dir2, FileSegment("256.txt")).getOrThrow()
        fileManager.createOrError(dir2, FileSegment("20.txt")).getOrThrow()
      }

      fileManager.createOrError(dir1, DirectorySegment("78")).getOrThrow().also { dir2 ->
        fileManager.createOrError(dir2, FileSegment("2.txt")).getOrThrow()
        fileManager.createOrError(dir2, FileSegment("256.txt")).getOrThrow()
        fileManager.createOrError(dir2, FileSegment("20.txt")).getOrThrow()
      }
    }

    val files = mutableListOf<AbstractFile>()
    fileManager.traverseDirectory(baseDir, true, TraverseMode.Both) { file -> files += file }

    val checkedDirectories = mutableSetOf<String>()

    files.forEach { file ->
      if (fileManager.isDirectory(file)) {
        checkedDirectories += file.getFullPath().splitIntoSegments().joinToString(separator = "/")
      } else {
        val path = file.getFullPath().splitIntoSegments().dropLast(1).joinToString(separator = "/")
        if (path !in checkedDirectories) {
          throw IllegalStateException("File was added before it's parent directory")
        }
      }
    }
  }

  /** Spaces and periods are used as they are (they used to be replaced with '_') */
  private fun unusualFileNamesTest(fileManager: FileManager, baseDir: AbstractFile) {
    val dir = createAndCheckName(fileManager, baseDir, listOf(DirectorySegment("12 3")), "12 3")
    createAndCheckName(fileManager, dir, listOf(FileSegment("123 4 5 .txt")), "123 4 5 .txt")
    createAndCheckName(
      fileManager,
      dir,
      listOf(DirectorySegment("test.dir"), FileSegment("Kuroba-dev v4.10.2-a9551c9.apk")),
      "Kuroba-dev v4.10.2-a9551c9.apk"
    )
    createAndCheckName(
      fileManager,
      dir,
      listOf(DirectorySegment("test....dir"), FileSegment("t.e.s.t......txt")),
      "t.e.s.t......txt"
    )
  }

  private fun createAndCheckName(
    fileManager: FileManager,
    parent: AbstractFile,
    segments: List<Segment>,
    expectedName: String
  ): AbstractFile {
    val file = fileManager.createOrError(parent, segments)
      .getOrElse { error -> throw TestException("Couldn't create $expectedName: $error") }

    if (!fileManager.exists(file)) {
      throw TestException("$expectedName doesn't exist after creating it")
    }

    val name = fileManager.getNameOrError(file).getOrThrow()
    check(name == expectedName) { "Wrong name: expected '$expectedName', got '$name'" }
    return file
  }

  private fun test1(fileManager: FileManager, baseDir: AbstractFile) {
    val externalFile = fileManager.createOrError(
      baseDir,
      DirectorySegment("123"),
      DirectorySegment("456"),
      DirectorySegment("789"),
      FileSegment("test123.txt")
    ).getOrThrow()

    if (!fileManager.exists(externalFile)) {
      throw TestException("Couldn't create test123.txt")
    }

    if (!fileManager.isFile(externalFile)) {
      throw TestException("test123.txt is not a file")
    }

    if (fileManager.isDirectory(externalFile)) {
      throw TestException("test123.txt is a directory")
    }

    if (fileManager.getNameOrError(externalFile).getOrThrow() != "test123.txt") {
      throw TestException("externalFile name != test123.txt")
    }

    val externalFile2Exists = baseDir.clone(
      DirectorySegment("123"),
      DirectorySegment("456"),
      DirectorySegment("789")
    )

    if (!fileManager.exists(externalFile2Exists)) {
      throw TestException("789 directory does not exist")
    }

    val dirToDelete = baseDir.clone(
      DirectorySegment("123")
    )

    fileManager.deleteOrError(dirToDelete).getOrThrow()
    if (fileManager.exists(dirToDelete)) {
      throw TestException("123 still exists after deleting it")
    }

    checkDirEmpty(fileManager, baseDir)
  }

  private fun test2(fileManager: FileManager, baseDir: AbstractFile) {
    val externalFile = fileManager.createOrError(
      baseDir,
      DirectorySegment("1234"),
      DirectorySegment("4566"),
      FileSegment("filename.json")
    ).getOrThrow()

    if (!fileManager.exists(externalFile)) {
      throw TestException("Couldn't create filename.json")
    }

    if (!fileManager.isFile(externalFile)) {
      throw TestException("filename.json is not a file")
    }

    if (fileManager.isDirectory(externalFile)) {
      throw TestException("filename.json is not a directory")
    }

    if (fileManager.getNameOrError(externalFile).getOrThrow() != "filename.json") {
      throw TestException("externalFile1 name != filename.json")
    }

    val dir = baseDir.clone(
      DirectorySegment("1234"),
      DirectorySegment("4566")
    )

    if (fileManager.getNameOrError(dir).getOrThrow() != "4566") {
      throw TestException("dir.name != 4566, name = " + fileManager.getNameOrError(dir).getOrThrow())
    }

    val foundFile = checkNotNull(fileManager.findFileOrError(dir, "filename.json").getOrThrow()) {
      "Couldn't find filename.json"
    }
    if (!fileManager.exists(foundFile)) {
      throw TestException("Couldn't find filename.json")
    }
  }

  private fun test3(fileManager: FileManager, baseDir: AbstractFile) {
    val externalFile = fileManager.createOrError(
      baseDir,
      DirectorySegment("123"),
      DirectorySegment("456"),
      DirectorySegment("789"),
      FileSegment("test123.txt")
    ).getOrThrow()

    if (!fileManager.exists(externalFile)) {
      throw TestException("Couldn't create test123.txt")
    }

    for (i in 0 until 1000) {
      if (!fileManager.exists(externalFile)) {
        throw TestException("Does not exist")
      }

      if (!fileManager.isFile(externalFile)) {
        throw TestException("Not a file")
      }

      if (fileManager.isDirectory(externalFile)) {
        throw TestException("Is a directory")
      }
    }
  }

  private fun basicFileTests(fileManager: FileManager, baseDir: AbstractFile) {
    val createdDir1 =  run {
      val createdDir1 = fileManager.createDirOrError(baseDir, "1").getOrThrow()
      val createdDir2 = fileManager.createDirOrError(createdDir1, "2").getOrThrow()
      val createdDir3 = fileManager.createDirOrError(createdDir2, "3").getOrThrow()
      fileManager.createFileOrError(createdDir3, "file.txt").getOrThrow()

      return@run createdDir1
    }

    check(fileManager.isDirectory(createdDir1)) { "Dir 1 is not a dir" }
    check(!fileManager.isFile(createdDir1)) { "Dir 1 is a file" }
    check(fileManager.exists(createdDir1)) { "Dir 1 does not exist" }
    check(fileManager.getNameOrError(createdDir1).getOrThrow() == "1") { "Dir 1 has wrong name" }
    check(fileManager.canRead(createdDir1)) { "Cannot read dir 1" }
    check(fileManager.canWrite(createdDir1)) { "Cannot write to dir 1" }

    val createdDir2 = checkNotNull(fileManager.findFileOrError(createdDir1, "2").getOrThrow()) { "Couldn't find dir 2" }
    check(fileManager.isDirectory(createdDir2)) { "Dir 2 is not a dir" }
    check(!fileManager.isFile(createdDir2)) { "Dir 2 is a file" }
    check(fileManager.exists(createdDir2)) { "Dir 2 does not exist" }
    check(fileManager.getNameOrError(createdDir2).getOrThrow() == "2") { "Dir 2 has wrong name" }
    check(fileManager.canRead(createdDir2)) { "Cannot read dir 2" }
    check(fileManager.canWrite(createdDir2)) { "Cannot write to dir 2" }

    val createdDir3 = checkNotNull(fileManager.findFileOrError(createdDir2, "3").getOrThrow()) { "Couldn't find dir 3" }
    check(fileManager.isDirectory(createdDir3)) { "Dir 3 is not a dir" }
    check(!fileManager.isFile(createdDir3)) { "Dir 3 is a file" }
    check(fileManager.exists(createdDir3)) { "Dir 3 does not exist" }
    check(fileManager.getNameOrError(createdDir3).getOrThrow() == "3") { "Dir 3 has wrong name" }
    check(fileManager.canRead(createdDir3)) { "Cannot read dir 3" }
    check(fileManager.canWrite(createdDir3)) { "Cannot write to dir 3" }

    val createdFile = checkNotNull(fileManager.findFileOrError(createdDir3, "file.txt").getOrThrow()) { "Couldn't find file.txt" }
    check(!fileManager.isDirectory(createdFile)) { "file.txt is a dir" }
    check(fileManager.isFile(createdFile)) { "file.txt is not a file" }
    check(fileManager.exists(createdFile)) { "file.txt does not exist" }
    check(fileManager.getNameOrError(createdFile).getOrThrow() == "file.txt") { "file.txt has wrong name" }
    check(fileManager.canRead(createdFile)) { "Cannot read file.txt" }
    check(fileManager.canWrite(createdFile)) { "Cannot write to file.txt" }

    val nonExistingDir = fileManager.newBaseDirectoryFileOrError<TestBaseDirectory>().getOrThrow()
      .clone(DirectorySegment("211314"))

    if (fileManager.exists(nonExistingDir)) {
      throw TestException("TestBaseDirectory exists when it shouldn't")
    }
  }

}