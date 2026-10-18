@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import android.net.Uri
import com.github.k1rakishou.fsaf.manager.base_directory.BaseDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    val baseDir = fm.newBaseDirectoryFile(TestBaseDirectory::class.java)
    assertNotNull(baseDir)
    assertEquals(listOf("file.txt"), fm.listFiles(baseDir!!).map { file -> fm.getName(file) })
  }

  @Test
  fun P11_newBaseDirectoryFile_withoutWriteAccess_isNull() {
    fm.registerBaseDir(TestBaseDirectory::class.java, TestBaseDirectory())
    env.revokeWritePermission()

    assertNull(fm.newBaseDirectoryFile(TestBaseDirectory::class.java))
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "{0}")
    fun backends() = listOf(Backend.SafPathIds, Backend.SafOpaqueIds)
  }
}
