package com.pixelperfect

import com.pixelperfect.work.CameraWatchFilter
import com.pixelperfect.work.CameraWatchFilter.Row
import org.junit.Assert.*
import org.junit.Test

class CameraWatchFilterTest {
    private val pkg = "com.pixelperfect"
    private val now = 1_000_000L
    private val enabledAt = now - 3600

    private fun row(
        id: Long, added: Long = enabledAt + id, rel: String? = "DCIM/Camera/", data: String? = null,
        name: String = "IMG_$id.jpg", mime: String? = "image/jpeg", pending: Boolean = false, owner: String? = "com.android.camera",
    ) = Row(id, name, mime, added, rel, data, pending, owner)

    private fun ok(r: Row, produced: Set<Long> = emptySet(), submitted: Set<Long> = emptySet()) =
        CameraWatchFilter.eligible(r, enabledAt, pkg, produced, submitted)

    @Test fun cameraPhotoIsEligible() = assertTrue(ok(row(1)))

    @Test fun ownOutputsAreNeverEligible() {
        assertFalse(ok(row(1, rel = "Pictures/PixelPerfect/")))
        assertFalse(ok(row(2, owner = pkg)))                       // written by this app into DCIM/Camera
        assertFalse(ok(row(3), produced = setOf(3L)))              // savedUri of an item
        assertFalse(ok(row(4), submitted = setOf(4L)))             // already handed to the pipeline
        assertFalse(ok(row(5, name = "IMG_5_pp.jpg")))             // default output name
        assertFalse(ok(row(6, name = "IMG_6_pp_2.webp")))
        assertTrue(ok(row(7, name = "IMG_7_app.jpg")))
    }

    @Test fun onlyCameraFoldersAndImageTypes() {
        assertFalse(ok(row(1, rel = "Pictures/Screenshots/")))
        assertFalse(ok(row(2, rel = "Download/")))
        assertTrue(ok(row(3, rel = "DCIM/Camera")))                // no trailing slash
        assertFalse(ok(row(4, mime = "image/gif")))
        assertFalse(ok(row(5, mime = null)))
        assertTrue(ok(row(6, mime = "image/HEIC")))
        // API 26-28: absolute path instead of RELATIVE_PATH
        assertTrue(ok(row(7, rel = null, data = "/storage/emulated/0/DCIM/Camera/IMG_7.jpg")))
        assertFalse(ok(row(8, rel = null, data = "/storage/emulated/0/Pictures/PixelPerfect/IMG_8.jpg")))
        assertFalse(ok(row(9, rel = null, data = null)))
    }

    @Test fun photosFromBeforeEnablingAreSkipped() {
        assertFalse(ok(row(1, added = enabledAt - 1)))
        assertTrue(ok(row(2, added = enabledAt)))
    }

    @Test fun mediaIdParsing() {
        assertEquals(42L, CameraWatchFilter.mediaId("content://media/external/images/media/42"))
        assertEquals(7L, CameraWatchFilter.mediaId("content://media/picker/0/com.android.providers.media.photopicker/media/7"))
        assertNull(CameraWatchFilter.mediaId("content://com.other.provider/files/42"))
        assertNull(CameraWatchFilter.mediaId("content://media/external/images/media"))
    }

    private fun plan(rows: List<Row>, last: Long = enabledAt, limit: Int = 30, submitted: Set<Long> = emptySet()) =
        CameraWatchFilter.plan(rows, last, enabledAt, now, pkg, emptySet(), submitted, limit)

    @Test fun limitLeavesTheRestForNextRun() {
        val rows = (1L..50L).map { row(it, added = enabledAt + it) }
        val p = plan(rows, limit = 30)
        assertEquals((1L..30L).toList(), p.selected.map { it.id })
        assertEquals(enabledAt + 30, p.newLastScanSec)
        // next run: rows with DATE_ADDED >= newLast; row 30 is filtered by the submitted list
        val p2 = plan(rows.filter { it.dateAddedSec >= p.newLastScanSec }, last = p.newLastScanSec, submitted = (1L..30L).toSet())
        assertEquals((31L..50L).toList(), p2.selected.map { it.id })
    }

    @Test fun positionStaysBehindRecentPendingRowsAndNow() {
        val rows = listOf(
            row(1, added = enabledAt + 10),
            row(2, added = now - 60, pending = true),
            row(3, added = now - 30),
        )
        val p = plan(rows)
        assertEquals(listOf(1L, 3L), p.selected.map { it.id })
        assertEquals(enabledAt + 10, p.newLastScanSec) // held before the pending row
        // never ahead of now - grace, never backwards
        val q = plan(listOf(row(5, added = now - 5)), last = enabledAt + 100)
        assertEquals(now - CameraWatchFilter.PENDING_GRACE_SEC, q.newLastScanSec)
        val r = plan(emptyList(), last = now - 10)
        assertEquals(now - 10, r.newLastScanSec)
    }

    @Test fun ineligibleRowsStillAdvanceThePosition() {
        val rows = listOf(row(1, rel = "Pictures/PixelPerfect/", added = enabledAt + 100), row(2, owner = pkg, added = enabledAt + 200))
        val p = plan(rows)
        assertTrue(p.selected.isEmpty())
        assertEquals(enabledAt + 200, p.newLastScanSec)
    }
}
