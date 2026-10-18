package com.github.k1rakishou.fsaf

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.github.k1rakishou.fsaf.document_file.CachingDocumentFile
import com.github.k1rakishou.fsaf.file.AbstractFile
import com.github.k1rakishou.fsaf.file.ExternalFile
import com.github.k1rakishou.fsaf.file.FileSegment
import com.github.k1rakishou.fsaf.file.Root
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File

/**
 * Checks FileManager.areTheSame() / isChildOfDirectory() (the "experimental" storage id + path
 * extraction) against cases with a known right answer. Collects every wrong answer and fails once
 * at the end, so one run shows all of them.
 * */
class PathComparisonTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val fm = TestEnvironment.newFileManager()
  private val wrong = mutableListOf<String>()

  private val externalStorage = Environment.getExternalStorageDirectory()

  @Test
  fun areTheSame_andIsChildOfDirectory() {
    Log.i(TAG, "externalStorage = $externalStorage, filesDir = ${context.filesDir}")

    // --- Internal storage (filesDir), raw vs raw ---
    val internalDir = File(context.filesDir, "cmp_dir").apply { deleteRecursively(); mkdirs() }
    File(internalDir, "sub").mkdirs()
    File(internalDir, "sub/a.txt").writeText("a")
    File(context.filesDir, "cmp_dir_other").mkdirs()

    check("internal: same file", true, fm.areTheSame(raw(internalDir, "sub/a.txt"), raw(internalDir, "sub/a.txt")))
    check("internal: different files", false, fm.areTheSame(raw(internalDir, "sub/a.txt"), raw(internalDir, "sub")))
    check("internal: child", true, fm.isChildOfDirectory(raw(internalDir), raw(internalDir, "sub/a.txt")))
    check("internal: direct child", true, fm.isChildOfDirectory(raw(internalDir, "sub"), raw(internalDir, "sub/a.txt")))
    check("internal: not a child", false, fm.isChildOfDirectory(raw(internalDir, "sub"), raw(internalDir)))
    check(
      "internal: sibling with a common name prefix",
      false,
      fm.isChildOfDirectory(raw(internalDir), fm.fromRawFile(File(context.filesDir, "cmp_dir_other")))
    )

    // --- Internal storage vs SAF: never the same file, never a child ---
    val internalFile = raw(internalDir, "sub/a.txt")
    check("internal raw vs SAF primary:Download/a.txt", false, fm.areTheSame(internalFile, saf("primary:Download", "a.txt")))

    // A folder in shared storage that happens to be called like the internal path
    // (/storage/emulated/0/data/user/0/<pkg>/files/...), a different file
    val internalRelative = internalFile.getFullPath().removePrefix("/")
    val lookalikeParent = "primary:" + internalRelative.substringBeforeLast('/')
    check(
      "internal raw vs SAF primary:${internalRelative} (shared storage lookalike)",
      false,
      fm.areTheSame(internalFile, saf(lookalikeParent, "a.txt"))
    )

    // --- External storage (for comparison) ---
    val download = File(externalStorage, "Download")
    check(
      "external raw /…/Download/a.txt vs SAF primary:Download/a.txt",
      true,
      fm.areTheSame(fm.fromRawFile(File(download, "a.txt")), saf("primary:Download", "a.txt"))
    )

    val appExternal = context.getExternalFilesDir(null)!!.apply { mkdirs() }
    val appExternalRelative = appExternal.absolutePath.removePrefix(externalStorage.absolutePath).trim('/')
    check(
      "app-specific external raw vs SAF primary:$appExternalRelative/a.txt",
      true,
      fm.areTheSame(fm.fromRawFile(File(appExternal, "a.txt")), saf("primary:$appExternalRelative", "a.txt"))
    )
    check(
      "raw app-specific external dir is parent of SAF file inside it",
      true,
      fm.isChildOfDirectory(fm.fromRawFile(appExternal), saf("primary:$appExternalRelative", "a.txt"))
    )

    check(
      "SD card raw vs SAF 1234-ABCD:Download/a.txt",
      true,
      fm.areTheSame(fm.fromRawFile(File("/storage/1234-ABCD/Download/a.txt")), saf("1234-ABCD:Download", "a.txt"))
    )

    check(
      "external raw through /sdcard vs SAF primary:Download/a.txt",
      true,
      fm.areTheSame(fm.fromRawFile(File("/sdcard/Download/a.txt")), saf("primary:Download", "a.txt"))
    )
    check(
      "external raw /…/Documents/a.txt vs SAF home:a.txt (the Documents root)",
      true,
      fm.areTheSame(fm.fromRawFile(File(externalStorage, "Documents/a.txt")), saf("home:", "a.txt"))
    )
    check(
      "internal raw dir is not parent of a SAF file",
      false,
      fm.isChildOfDirectory(raw(internalDir), saf(lookalikeParent, "a.txt"))
    )
    check(
      "external raw vs a different provider's \"primary:Download/a.txt\"",
      false,
      fm.areTheSame(fm.fromRawFile(File(download, "a.txt")), saf("primary:Download", "a.txt", "com.example.other.documents"))
    )

    // --- SAF vs SAF through the test providers (real directories, isChildOfDirectory queries) ---
    for ((backend, findPathSupported) in listOf(
      Backend.SafPathIds to true,
      Backend.SafOpaqueIds to true,
      Backend.SafOpaqueIds to false
    )) {
      val name = "$backend" + if (findPathSupported) "" else " (no findDocumentPath)"
      val env = TestEnvironment(backend)
      backend.provider!!.setFindPathSupported(findPathSupported)
      env.createOnDisk("a/b/c.txt", "c")
      env.createOnDisk("a2/d.txt", "d")
      val dir = env.baseDir.clone(TestEnvironment.segments("a"))
      val file = env.baseDir.clone(TestEnvironment.segments("a/b/c.txt"))
      val flatDir = fm.flattenSegmentsOrError(dir).getOrThrow()!!
      val flatFile = fm.flattenSegmentsOrError(file).getOrThrow()!!

      check("$name: deep child (segments)", true, fm.isChildOfDirectory(dir, file))
      check("$name: deep child (flattened)", true, fm.isChildOfDirectory(flatDir, flatFile))
      check("$name: dir is not its own child", false, fm.isChildOfDirectory(flatDir, flatDir))
      check("$name: parent is not a child", false, fm.isChildOfDirectory(flatDir, env.baseDir))
      check(
        "$name: file in a sibling is not a child",
        false,
        fm.isChildOfDirectory(flatDir, fm.flattenSegmentsOrError(env.baseDir.clone(TestEnvironment.segments("a2/d.txt"))).getOrThrow()!!)
      )

      if (backend == Backend.SafOpaqueIds && findPathSupported) {
        // Answered by the provider in one call, no searching
        env.resetStats()
        fm.isChildOfDirectory(flatDir, flatFile)
        check("$name: no listing needed", true, env.stats().queryChildDocuments.get() == 0)
      }
    }

    if (wrong.isNotEmpty()) {
      throw AssertionError("${wrong.size} wrong answer(s):\n" + wrong.joinToString("\n"))
    }
  }

  private fun check(case: String, expected: Boolean, actual: Boolean) {
    Log.i(TAG, "${if (expected == actual) "ok   " else "WRONG"} $case: expected $expected, got $actual")
    if (expected != actual) {
      wrong += "$case: expected $expected, got $actual"
    }
  }

  private fun raw(dir: File, relative: String? = null): AbstractFile {
    return fm.fromRawFile(if (relative == null) dir else File(dir, relative))
  }

  /**
   * An ExternalFile for [parentDocId] + [fileName] inside a tree at [parentDocId], built without
   * talking to the provider (so it also works for providers this app has no access to).
   * */
  private fun saf(
    parentDocId: String,
    fileName: String,
    authority: String = "com.android.externalstorage.documents"
  ): AbstractFile {
    val treeUri = DocumentsContract.buildTreeDocumentUri(authority, parentDocId)
    val parentUri: Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
    val holder = CachingDocumentFile(context, DocumentFile.fromTreeUri(context, parentUri)!!)
    return ExternalFile(context, Root.DirRoot(holder), listOf(FileSegment(fileName)))
  }

  companion object {
    private const val TAG = "FSAF_PATHS"
  }
}
