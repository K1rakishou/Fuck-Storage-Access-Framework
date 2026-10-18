package com.github.k1rakishou.fsaf_test_app.tests

import com.github.k1rakishou.fsaf.FileManager
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.system.measureTimeMillis

class CreateFilesTest(
  tag: String
) : BaseTest(tag) {

  fun runTests(fileManager: FileManager, baseDir: AbstractFile) {
    runTest(fileManager, baseDir) {
      val time = measureTimeMillis {
        testCreateBunchOfFilesEachAtATime(fileManager, baseDir)
      }

      log("testCreateBunchOfFilesEachAtATime took ${time}ms")
    }

    runTest(fileManager, baseDir) {
      testCreateFileWithTheSameNameShouldNotCreateNewFile(fileManager, baseDir)
    }
  }

  private fun testCreateFileWithTheSameNameShouldNotCreateNewFile(
    fileManager: FileManager,
    baseDir: AbstractFile
  ) {
    val dir1 = fileManager.createDirOrError(baseDir, "test").getOrThrow()
    if (!fileManager.exists(dir1) || !fileManager.isDirectory(dir1)) {
      throw TestException("Couldn't create directory")
    }

    fileManager.createOrError(dir1).getOrThrow()

    val dir2 = fileManager.createDirOrError(baseDir, "test").getOrThrow()
    if (!fileManager.exists(dir2) || !fileManager.isDirectory(dir2)) {
      throw TestException("Couldn't create directory")
    }

    fileManager.createOrError(dir2).getOrThrow()

    val totalFiles = fileManager.listFilesOrError(baseDir).getOrThrow().size
    if (totalFiles != 1) {
      throw TestException("New file was created when it shouldn't have been, totalFiles = $totalFiles")
    }
  }

  private fun testCreateBunchOfFilesEachAtATime(fileManager: FileManager, baseDir: AbstractFile) {
    val dir = fileManager.createDirOrError(
      baseDir,
      "test"
    ).getOrThrow()

    if (!fileManager.exists(dir) || !fileManager.isDirectory(dir)) {
      throw TestException("Couldn't create directory")
    }

    val files = 25

    for (i in 0 until files) {
      val fileName = "${i}.txt"

      val createdFile = fileManager.createOrError(
        dir,
        DirectorySegment(i.toString()),
        FileSegment(fileName)
      ).getOrThrow()

      if (!fileManager.exists(createdFile) || !fileManager.isFile(createdFile)) {
        throw TestException("Couldn't create file name")
      }

      if (fileManager.getNameOrError(createdFile).getOrThrow() != fileName) {
        throw TestException("Bad name ${fileManager.getNameOrError(createdFile).getOrThrow()}")
      }

      fileManager.getOutputStreamOrError(createdFile).getOrThrow().use { os ->
        DataOutputStream(os).use { dos ->
          dos.writeUTF(fileName)
        }
      }

      fileManager.getInputStreamOrError(createdFile).getOrThrow().use { `is` ->
        DataInputStream(`is`).use { dis ->
          val readString = dis.readUTF()

          if (readString != fileName) {
            throw TestException("Wrong value read, expected = ${fileName}, actual = ${readString}")
          }
        }
      }
    }
  }

}