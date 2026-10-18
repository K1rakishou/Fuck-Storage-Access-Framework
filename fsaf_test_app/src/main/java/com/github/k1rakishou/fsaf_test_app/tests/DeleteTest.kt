package com.github.k1rakishou.fsaf_test_app.tests

import com.github.k1rakishou.fsaf.FileManager
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf_test_app.TestBaseDirectory
import kotlin.system.measureTimeMillis

class DeleteTest(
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
  }

  private fun test2(fileManager: FileManager, baseDir: AbstractFile) {
    fileManager.createUnsafeOrError(baseDir, "/123/456/789").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/1.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/2.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/3.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/4.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/5.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/6.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/7.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/8.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/9.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/10.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/11.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/12.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/13.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/14.txt").getOrThrow()
    fileManager.createUnsafeOrError(baseDir, "/123/456/789/15.txt").getOrThrow()

    val outerDirectory = baseDir.cloneUnsafe("123")
    fileManager.deleteOrError(outerDirectory).getOrThrow()

    check(!fileManager.exists(baseDir.cloneUnsafe("123"))) { "123 still exists" }
    check(fileManager.findFileOrError(baseDir, "123").getOrThrow() == null) { "123 still exists" }
  }

  fun test1(fileManager: FileManager, baseDir: AbstractFile) {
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

    kotlin.run {
      val file = fileManager.newBaseDirectoryFileOrError<TestBaseDirectory>().getOrThrow()
        .cloneUnsafe("/123/456/678/test123.txt")

      fileManager.deleteOrError(file).getOrThrow()
      check(!fileManager.exists(file)) { "test123.txt still exists" }
    }

    kotlin.run {
      val file = fileManager.newBaseDirectoryFileOrError<TestBaseDirectory>().getOrThrow()
        .cloneUnsafe("/123/456/678")

      fileManager.deleteOrError(file).getOrThrow()
      check(!fileManager.exists(file)) { "678 still exists" }
    }

    kotlin.run {
      val file = fileManager.newBaseDirectoryFileOrError<TestBaseDirectory>().getOrThrow()
        .cloneUnsafe("/123/456")

      fileManager.deleteOrError(file).getOrThrow()
      check(!fileManager.exists(file)) { "456 still exists" }
    }

    kotlin.run {
      val file = fileManager.newBaseDirectoryFileOrError<TestBaseDirectory>().getOrThrow()
        .cloneUnsafe("/123")

      fileManager.deleteOrError(file).getOrThrow()
      check(!fileManager.exists(file)) { "123 still exists" }
    }

    kotlin.run {
      val file = fileManager.newBaseDirectoryFileOrError<TestBaseDirectory>().getOrThrow()
        .cloneUnsafe("/123")

      fileManager.deleteOrError(file).getOrThrow()
    }
  }
}