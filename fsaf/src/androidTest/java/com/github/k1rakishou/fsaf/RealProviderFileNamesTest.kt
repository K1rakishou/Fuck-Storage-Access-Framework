package com.github.k1rakishou.fsaf

import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.k1rakishou.fsaf.util.SAFHelper
import com.github.k1rakishou.fsaf.util.StorageLocations
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks against the real ExternalStorageProvider which characters it changes in names of created
 * documents, and that FSAF predicts exactly that (SAFHelper.invalidFatFileNameChars() and
 * replaceInvalidFatFileNameChars(), used by BadPathSymbolResolutionStrategy). The test providers
 * only emulate the provider, so this is what keeps the emulation and the character list honest.
 *
 * The provider is called directly with MANAGE_DOCUMENTS adopted from the shell, so no picker UI is
 * needed. Documents are created in a temporary directory in Download and deleted afterwards.
 * */
@RunWith(AndroidJUnit4::class)
class RealProviderFileNamesTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val contentResolver = instrumentation.targetContext.contentResolver
  private lateinit var testDirUri: Uri

  @Before
  fun setUp() {
    // adoptShellPermissionIdentity(String...) is API 29+
    assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
    instrumentation.uiAutomation.adoptShellPermissionIdentity(MANAGE_DOCUMENTS)

    val downloadUri = DocumentsContract.buildDocumentUri(StorageLocations.EXTERNAL_STORAGE_AUTHORITY, DOWNLOAD_DOC_ID)
    testDirUri = checkNotNull(
      DocumentsContract.createDocument(
        contentResolver,
        downloadUri,
        DocumentsContract.Document.MIME_TYPE_DIR,
        "fsaf_file_names_test_${System.currentTimeMillis()}"
      )
    ) { "Couldn't create the test directory in Download" }
  }

  @After
  fun tearDown() {
    if (::testDirUri.isInitialized) {
      DocumentsContract.deleteDocument(contentResolver, testDirUri)
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      instrumentation.uiAutomation.dropShellPermissionIdentity()
    }
  }

  @Test
  fun providerChangesExactlyTheCharactersFsafReplaces() {
    val mismatches = mutableListOf<String>()
    val changedByProvider = mutableListOf<String>()

    for (ch in CHARACTERS) {
      // No extension and octet-stream, so that the provider's extension fix-up doesn't interfere
      val name = "a${ch}b"
      val expected = SAFHelper.replaceInvalidFatFileNameChars(name)

      val actual = createAndGetName(name)
      if (actual != name) {
        changedByProvider += ch
      }

      if (actual != expected) {
        mismatches += "${describe(ch)}: created \"$name\", provider made \"$actual\", FSAF expected \"$expected\""
      }

      val fsafSaysInvalid = SAFHelper.invalidFatFileNameChars(name).isNotEmpty()
      if (fsafSaysInvalid != (actual != name)) {
        mismatches += "${describe(ch)}: invalidFatFileNameChars() says invalid = $fsafSaysInvalid, provider changed it = ${actual != name}"
      }
    }

    android.util.Log.i(
      TAG,
      "Characters changed by the provider: ${changedByProvider.joinToString(" ") { ch -> describe(ch) }}"
    )

    assertTrue(mismatches.joinToString("\n", prefix = "${mismatches.size} mismatches:\n"), mismatches.isEmpty())
  }

  /** Creates [name] in the test directory and returns the name the provider actually gave it */
  private fun createAndGetName(name: String): String {
    val created = checkNotNull(
      DocumentsContract.createDocument(contentResolver, testDirUri, "application/octet-stream", name)
    ) { "The provider didn't create \"$name\"" }

    try {
      // Path-based document id: "primary:Download/<test dir>/<name>"
      return DocumentsContract.getDocumentId(created).substringAfterLast('/')
    } finally {
      DocumentsContract.deleteDocument(contentResolver, created)
    }
  }

  private fun describe(ch: String): String {
    val codePoint = ch.codePointAt(0)
    val isInvisible = Character.isISOControl(codePoint) ||
      Character.isSpaceChar(codePoint) ||
      Character.getType(codePoint) == Character.FORMAT.toInt()

    return if (isInvisible) "U+%04X".format(codePoint) else "'$ch'"
  }

  companion object {
    private const val TAG = "RealProviderFileNamesTest"
    private const val MANAGE_DOCUMENTS = "android.permission.MANAGE_DOCUMENTS"
    private const val DOWNLOAD_DOC_ID = "primary:Download"

    /**
     * Every ASCII character and a selection of non-ASCII ones, one code point each: Latin with
     * diacritics, Cyrillic, RTL scripts (Hebrew, Arabic, Persian), bidi control characters, CJK,
     * emoji and invisible spaces
     * */
    private val CHARACTERS: List<String> = (0x00..0x7F).map { code -> code.toChar().toString() } +
      listOf(
        "é", "ß",
        // Cyrillic
        "ж", "Я",
        // Hebrew
        "א", "ש", "ך",
        // Arabic, Persian
        "ب", "ع", "ء", "پ",
        // Right-to-left mark, right-to-left override, Arabic letter mark
        "‏", "‮", "؜",
        "日", "😀",
        // Zero-width space, no-break space
        "​", " "
      )
  }
}
