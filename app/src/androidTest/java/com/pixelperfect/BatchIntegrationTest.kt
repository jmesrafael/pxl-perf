package com.pixelperfect

import android.net.Uri
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.pixelperfect.data.SelectedImage
import com.pixelperfect.data.Status
import com.pixelperfect.engine.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File

/** Room + WorkManager + worker + MediaStore export + FileProvider share, on a real runtime. */
class BatchIntegrationTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = ctx.applicationContext as PixelPerfectApp
    private val repo get() = app.repo
    private val dao get() = repo.db.dao()
    private lateinit var dir: File

    @Before fun setUp() { dir = File(ctx.cacheDir, "bi").apply { deleteRecursively(); mkdirs() } }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun img(f: File, w: Int = 0, h: Int = 0, edit: EditSpec = EditSpec()) = SelectedImage(Uri.fromFile(f), f.name, f.length(), w, h, edit = edit)

    private fun waitDone(jobId: Long, timeoutMs: Long = 120_000) = runBlocking<Unit> {
        withTimeout(timeoutMs) { while (dao.job(jobId)!!.status.let { it == Status.QUEUED || it == Status.RUNNING }) delay(200) }
    }

    @Test fun batch_runs_persists_continuesAfterFailure_retries_saves_shares() = runBlocking<Unit> {
        val good1 = TestImages.saveJpeg(TestImages.photo(2400, 1800, 1), File(dir, "one.jpg"), 95, orientation = 6, gps = true)
        val bad = File(dir, "broken.jpg").apply { writeBytes(ByteArray(900) { 3 }) }
        val good2 = TestImages.saveJpeg(TestImages.quadrants(1200, 800), File(dir, "two.jpg"), 95)
        val images = listOf(
            img(good1, 2400, 1800), img(bad, 10, 10), img(good2, 1200, 800, EditSpec(90, NormRect(0f, 0f, 0.5f, 0.5f))),
        )
        val opts = ProcessOptions(preset = ResizePreset.INSTAGRAM)
        val id = repo.createJob(images.filter { it.problem == null }, opts)
        // duplicate protection: identical request while active returns the same job
        val dup = repo.createJob(images, opts)
        assertEquals("duplicate job must be coalesced while active", id, dup)
        waitDone(id)

        val items = dao.items(id)
        assertEquals(3, items.size)
        assertEquals(listOf(Status.DONE, Status.FAILED, Status.DONE), items.map { it.status })
        assertNotNull("failure message is user-readable", items[1].error); assertTrue(items[1].error!!.isNotBlank())
        assertEquals(Status.DONE, dao.job(id)!!.status)
        items.filter { it.status == Status.DONE }.forEach {
            val f = File(it.outPath!!); assertTrue(f.exists()); assertEquals(f.length(), it.outBytes); assertTrue(it.outBytes < it.srcBytes)
            assertEquals(100, it.progress)
        }
        assertEquals("portrait after exif6 keeps Instagram width", 1080, items[0].outW); assertEquals(1440, items[0].outH)
        assertFalse("GPS removed", MetadataCopier.hasGps(File(items[0].outPath!!)))
        assertEquals(400, items[2].outW); assertEquals(600, items[2].outH) // rotate 90: 800x1200, crop top-left quarter
    }

    @Test fun retryFailed_requeuesOnlyFailedItems() = runBlocking<Unit> {
        val good = TestImages.saveJpeg(TestImages.photo(800, 600), File(dir, "g.jpg"))
        val bad = File(dir, "b.jpg").apply { writeBytes(ByteArray(300) { 9 }) }
        val id = repo.createJob(listOf(img(good, 800, 600), img(bad, 10, 10)), ProcessOptions(preset = ResizePreset.WHATSAPP))
        waitDone(id)
        assertEquals(1, dao.items(id).count { it.status == Status.FAILED })
        val goodOut = dao.items(id).first { it.status == Status.DONE }.outPath
        // make the broken file valid, then retry
        TestImages.saveJpeg(TestImages.photo(640, 480), bad)
        repo.retryFailed(id); waitDone(id)
        val after = dao.items(id)
        assertTrue("all done after retry", after.all { it.status == Status.DONE })
        assertEquals("completed result untouched", goodOut, after.first { it.name == "g.jpg" }.outPath)
    }

    @Test fun cancel_stopsRemainingWork() = runBlocking<Unit> {
        val files = (1..8).map { img(TestImages.saveJpeg(TestImages.photo(3000, 2000, it), File(dir, "c$it.jpg")), 3000, 2000) }
        val id = repo.createJob(files, ProcessOptions(preset = ResizePreset.ORIGINAL))
        delay(1500); repo.cancel(id); delay(2500)
        assertEquals(Status.CANCELLED, dao.job(id)!!.status)
        val st = dao.items(id).map { it.status }
        assertTrue("no item left running/queued: $st", st.none { it == Status.RUNNING || it == Status.QUEUED })
        assertTrue("some work was cancelled: $st", st.any { it == Status.CANCELLED })
    }

    @Test fun saveToGallery_andShare() = runBlocking<Unit> {
        val f = TestImages.saveJpeg(TestImages.photo(900, 600), File(dir, "export_me.jpg"))
        val id = repo.createJob(listOf(img(f, 900, 600)), ProcessOptions(preset = ResizePreset.ORIGINAL)); waitDone(id)
        val items = dao.items(id).filter { it.status == Status.DONE }
        assertEquals(1, repo.saveToGallery(items, SaveLocation.APP_FOLDER))
        val saved = dao.items(id)[0].savedUri!!
        ctx.contentResolver.openInputStream(Uri.parse(saved))!!.use { assertTrue(it.readBytes().size > 1000) }
        ctx.contentResolver.query(Uri.parse(saved), arrayOf(MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.MIME_TYPE), null, null, null)!!.use {
            assertTrue(it.moveToFirst()); assertTrue(it.getString(0).contains("PixelPerfect")); assertEquals("image/jpeg", it.getString(1))
        }
        assertEquals("second save is a no-op returning the same count", 1, repo.saveToGallery(dao.items(id), SaveLocation.APP_FOLDER))
        val share = repo.shareIntent(items)!!
        assertEquals("android.intent.action.CHOOSER", share.action)
        val inner = share.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!
        val uri = inner.getParcelableExtra<Uri>(android.content.Intent.EXTRA_STREAM)!!
        ctx.contentResolver.openInputStream(uri)!!.use { assertTrue(it.readBytes().size > 1000) }
        // cleanup the exported file
        ctx.contentResolver.delete(Uri.parse(saved), null, null)
    }

    @Test fun persistedResults_surviveRepositoryRecreation() = runBlocking<Unit> {
        val f = TestImages.saveJpeg(TestImages.photo(700, 500), File(dir, "p.jpg"))
        val id = repo.createJob(listOf(img(f, 700, 500)), ProcessOptions(preset = ResizePreset.ORIGINAL)); waitDone(id)
        val db2 = com.pixelperfect.data.AppDb.create(ctx) // a fresh connection = what a restarted process sees
        val items = db2.dao().items(id)
        assertEquals(Status.DONE, items[0].status); assertTrue(File(items[0].outPath!!).exists())
        db2.close()
    }
}
