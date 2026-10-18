package com.github.k1rakishou.fsaf

import android.net.Uri
import com.github.k1rakishou.fsaf.manager.base_directory.BaseDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

@RunWith(Parameterized::class)
class BaseDirectoryTest(private val backend: Backend) {
  private val env = TestEnvironment(backend)
  private val fm = env.fileManager

  private inner class TestBaseDirectory : BaseDirectory() {
    override fun getDirUri(): Uri = env.treeUri()
    override fun getDirFile(): File? = null
    override fun currentActiveBaseDirType() = ActiveBaseDirType.SafBaseDir
  }

  @Test
  fun P11_newBaseDirectoryFile_withGrantedTree() {
    fm.registerBaseDir(TestBaseDirectory::class.java, TestBaseDirectory())
    env.createOnDisk("file.txt", "content")

    // The test grant isn't a persisted one, the app has access through it nonetheless
    val baseDir = fm.newBaseDirectoryFileOrError(TestBaseDirectory::class.java).getOrThrow()
    assertEquals(listOf("file.txt"), fm.listFilesOrError(baseDir).getOrThrow().map { file -> fm.getNameOrError(file).getOrThrow() })
  }

  @Test
  fun P11_newBaseDirectoryFile_withoutWriteAccess_isNull() {
    fm.registerBaseDir(TestBaseDirectory::class.java, TestBaseDirectory())
    env.revokeWritePermission()

    assertTrue(fm.newBaseDirectoryFileOrError(TestBaseDirectory::class.java).exceptionOrNull() is FsafException.NoPermission)
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
