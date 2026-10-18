package com.github.k1rakishou.fsaf.util

import com.github.k1rakishou.fsaf.extensions.uriTypes
import java.io.File
import java.util.regex.Pattern


internal object FSAFUtils {

  /**
   * I've encountered at least 3 different types of separators
   * */
  internal const val ENCODED_SEPARATOR = "%2F"
  private const val FILE_SEPARATOR1 = "/"
  private const val FILE_SEPARATOR2 = "\\"
  private val SPLIT_PATTERN = Pattern.compile("%2F|/|\\\\")

  @JvmStatic
  fun splitIntoSegments(path: String): List<String> {
    if (path.isEmpty()) {
      return emptyList()
    }

    val uriType = uriTypes.firstOrNull { type -> path.startsWith(type) }
    val string = if (uriType != null) {
      path.substring(uriType.length, path.length)
    } else {
      path
    }

    return if (string.contains(FILE_SEPARATOR1)
      || string.contains(FILE_SEPARATOR2)
      || string.contains(ENCODED_SEPARATOR)
    ) {
      val split = string
        .split(SPLIT_PATTERN)
        .filter { name -> name.isNotBlank() }

      split
    } else {
      listOf(string)
    }
  }

  /**
   * Merges paths that are fully contained in other paths, e.g.:
   *
   * "/123" and "/123/456" and "/123/456/789" -> "/123/456/789"
   * or
   * "/123/456" and "/123/456" -> "/123/456"
   * or
   * "/123/456" and "/123" -> "/123/456"
   * */
  internal fun mergePaths(pathList: List<String>): List<String> {
    if (pathList.isEmpty()) {
      return emptyList()
    }

    val capacity = if (pathList.size <= 1) {
      1
    } else {
      pathList.size / 2
    }

    val processed = HashSet<Int>(capacity)
    val filtered = HashSet<Int>(capacity)

    for (i in pathList.indices) {
      for (j in pathList.indices) {
        if (i == j) {
          continue
        }

        if (i in processed || i in filtered || j in processed || j in filtered) {
          continue
        }

        val path1 = pathList[i]
        val path2 = pathList[j]

        if (path1.length > path2.length) {
          continue
        }

        if (path2.contains(path1)) {
          filtered += i
          processed += i
        }
      }
    }

    return pathList.filterIndexed { index, _ -> index !in filtered }
  }

  /**
   * Deletes all of the directory's contents and the directory itself if [deleteRootDir] is true
   * */
  internal fun deleteDirectory(directory: File, deleteRootDir: Boolean, depth: Int = 0): Boolean {
    if (!directory.isDirectory) {
      return false
    }

    val files = directory.listFiles()
    if (files != null) {
      for (f in files) {
        if (f.isDirectory) {
          if (!deleteDirectory(f, deleteRootDir, depth + 1)) {
            return false
          }
        } else {
          if (!f.delete()) {
            return false
          }
        }
      }
    }

    if (deleteRootDir || depth > 0) {
      return directory.delete()
    }

    return true
  }

}
