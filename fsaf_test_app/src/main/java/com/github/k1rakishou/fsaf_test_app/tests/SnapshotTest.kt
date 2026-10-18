package com.github.k1rakishou.fsaf_test_app.tests

import android.content.Context
import com.github.k1rakishou.fsaf.FileManager
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.DirectorySegment
import com.github.k1rakishou.fsaf.file.FileSegment
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.system.measureTimeMillis

class SnapshotTest(
  private val context: Context,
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
    val snapshotFileManager = fileManager.createSnapshotOrError(baseDir, true).getOrThrow()
    val testString = "test string"

    snapshotFileManager.createOrError(baseDir, listOf(DirectorySegment("123"))).getOrThrow().also { innerDir1 ->
      snapshotFileManager.createOrError(innerDir1, listOf(FileSegment("test.txt"))).getOrThrow().also { file ->
        check(snapshotFileManager.canRead(file)) { "cannot read ${file.getFullPath()}" }
        check(snapshotFileManager.canWrite(file)) { "cannot write to ${file.getFullPath()}" }
        check(snapshotFileManager.isFile(file)) { "file ${file.getFullPath()} is not a file" }
        check(!snapshotFileManager.isDirectory(file)) { "file ${file.getFullPath()} is a directory" }

        snapshotFileManager.getOutputStreamOrError(file).getOrThrow().use { stream ->
          DataOutputStream(stream).use { dos ->
            dos.writeUTF(testString)
          }
        }

        snapshotFileManager.getInputStreamOrError(file).getOrThrow().use { stream ->
          DataInputStream(stream).use { dis ->
            val actual = dis.readUTF()

            check(actual == testString) { "Expected to read ${testString} but actual is $actual" }
          }
        }

        snapshotFileManager.deleteOrError(file).getOrThrow()
        check(!snapshotFileManager.exists(file)) { "file ${file.getFullPath()} still exists" }
      }

      snapshotFileManager.deleteOrError(innerDir1).getOrThrow()
      check(!snapshotFileManager.exists(innerDir1)) { "directory ${innerDir1} still exists" }
    }

    check(fileManager.exists(baseDir)) { "BaseDir was deleted during test!" }
  }

  private fun test1(fileManager: FileManager, baseDir: AbstractFile) {
    val dir = fileManager.createDirOrError(
      baseDir,
      "test"
    ).getOrThrow()

    if (!fileManager.exists(dir) || !fileManager.isDirectory(dir)) {
      throw TestException("Couldn't create directory")
    }

    createFiles(fileManager, dir)

    val snapshotFileManager = fileManager.createSnapshotOrError(dir, true).getOrThrow()
    val innerDir1 = snapshotFileManager.listFilesOrError(dir).getOrThrow().firstOrNull()
      ?: throw TestException("Failed to find inner_dir1")
    val innerDir2 = snapshotFileManager.listFilesOrError(innerDir1).getOrThrow().firstOrNull()
      ?: throw TestException("Failed to find inner_dir2")

    val files = snapshotFileManager.listFilesOrError(innerDir2).getOrThrow()
    val tests = 5

    for (i in 0 until tests) {
      val time = measureTimeMillis {
        val fileNames = files.map { file -> fileManager.getNameOrError(file).getOrThrow() }.toSet()

        for ((index, file) in files.withIndex()) {
          val expectedName = "${index}.txt"

          if (expectedName !in fileNames) {
            throw TestException("[Iteration $i] File name ${expectedName} does not exist in fileNames")
          }

          if (!fileManager.exists(file)) {
            throw TestException("[Iteration $i] File ${file.getFullPath()} does not exist")
          }

          if (!fileManager.isFile(file)) {
            throw TestException("[Iteration $i] File ${file.getFullPath()} is not a file")
          }

          fileManager.getLength(file)
          fileManager.lastModified(file)

          if (!fileManager.canRead(file)) {
            throw TestException("[Iteration $i] Cannot read ${file.getFullPath()}")
          }

          if (!fileManager.canWrite(file)) {
            throw TestException("[Iteration $i] Cannot write to ${file.getFullPath()}")
          }
        }
      }

      log("withSnapshot test ${i} out of $tests, time = ${time}ms")
    }
  }

  private fun createFiles(
    fileManager: FileManager,
    dir: AbstractFile
  ) {
    val count = 25

    val innerDir1 = fileManager.createDirOrError(dir, "inner_dir1").getOrThrow()
    val innerDir2 = fileManager.createDirOrError(innerDir1, "innerDir2").getOrThrow()

    for (i in 0 until count) {
      val fileName = "${i}.txt"

      val createdFile = fileManager.createFileOrError(
        innerDir2,
        fileName
      ).getOrThrow()

      if (!fileManager.exists(createdFile)
        || !fileManager.isFile(createdFile)
      ) {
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