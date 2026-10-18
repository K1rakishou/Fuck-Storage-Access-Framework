@file:Suppress("DEPRECATION")

package com.github.k1rakishou.fsaf

import android.os.SystemClock
import com.github.k1rakishou.fsaf.TestEnvironment.Companion.segments
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A slow SAF call (here: listing a directory that takes 2 seconds) must not block other calls on
 * the same FileManager. It used to, because every FileManager method held one global lock.
 * */
class GlobalLockTest {
  private val saf = TestEnvironment(Backend.SafPathIds)
  private val raw = TestEnvironment(Backend.RawFiles)

  @After
  fun tearDown() {
    Backend.SafPathIds.provider!!.setListingDelay(0)
  }

  @Test
  fun slowSafCall_doesNotBlockOtherCalls() {
    val fm = saf.fileManager
    saf.createOnDisk("file.txt", "content")
    raw.createOnDisk("raw.txt", "content")
    val rawFile = fm.fromRawFile(raw.rootDir.resolve("raw.txt"))
    val safFile = saf.baseDir.clone(segments("file.txt"))

    Backend.SafPathIds.provider!!.setListingDelay(LISTING_DELAY_MS)

    val executor = Executors.newSingleThreadExecutor()
    try {
      val slowCall = executor.submit<Int> { fm.listFiles(saf.baseDir).size }

      // Let the slow listing start
      SystemClock.sleep(300)
      assertTrue("the slow call should still be running", !slowCall.isDone)

      val start = SystemClock.elapsedRealtime()
      assertTrue(fm.exists(rawFile))
      assertTrue(fm.exists(safFile))
      assertEquals("content", saf.read(safFile))
      val tookMs = SystemClock.elapsedRealtime() - start

      assertTrue("other calls took $tookMs ms while a slow call was running", tookMs < 1000)
      assertTrue("the slow call should still be running", !slowCall.isDone)

      assertEquals(1, slowCall.get(10, TimeUnit.SECONDS))
    } finally {
      executor.shutdownNow()
    }
  }

  companion object {
    private const val LISTING_DELAY_MS = 2000L
  }
}
