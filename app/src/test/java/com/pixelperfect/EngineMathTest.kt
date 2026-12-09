package com.pixelperfect

import com.pixelperfect.engine.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class GeometryTest {
    @Test fun orientation6_topLeftOfDisplayedIsBottomLeftOfRaw() {
        val t = Geometry.build(6, 0, 400, 300)
        assertEquals(300, t.finalW); assertEquals(400, t.finalH)
        val (fr, raw) = Geometry.cropRects(t, NormRect(0f, 0f, 0.5f, 0.5f))
        assertEquals(IRect(0, 0, 150, 200), fr)
        assertEquals(IRect(0, 150, 200, 300), raw)
    }

    @Test fun orientation8_topLeftOfDisplayedIsTopRightOfRaw() {
        val t = Geometry.build(8, 0, 400, 300)
        val (_, raw) = Geometry.cropRects(t, NormRect(0f, 0f, 0.5f, 0.5f))
        assertEquals(IRect(200, 0, 400, 150), raw)
    }

    @Test fun orientation3_and_mirrors() {
        val (_, r3) = Geometry.cropRects(Geometry.build(3, 0, 400, 300), NormRect(0f, 0f, 0.5f, 0.5f))
        assertEquals(IRect(200, 150, 400, 300), r3)
        val (_, r2) = Geometry.cropRects(Geometry.build(2, 0, 400, 300), NormRect(0f, 0f, 0.5f, 0.5f))
        assertEquals(IRect(200, 0, 400, 150), r2)
        val (_, r4) = Geometry.cropRects(Geometry.build(4, 0, 400, 300), NormRect(0f, 0f, 0.5f, 0.5f))
        assertEquals(IRect(0, 150, 200, 300), r4)
    }

    @Test fun transposeAndTransverse() {
        val t5 = Geometry.build(5, 0, 400, 300)
        assertEquals(300, t5.finalW)
        assertEquals(IRect(0, 0, 200, 150), Geometry.cropRects(t5, NormRect(0f, 0f, 0.5f, 0.5f)).second)
        val t7 = Geometry.build(7, 0, 400, 300)
        assertEquals(IRect(200, 150, 400, 300), Geometry.cropRects(t7, NormRect(0f, 0f, 0.5f, 0.5f)).second)
    }

    @Test fun userRotationComposesWithExif() {
        // rotate 90 cw on an upright image: displayed top-left = raw bottom-left
        val t = Geometry.build(1, 90, 400, 300)
        assertEquals(300, t.finalW); assertEquals(400, t.finalH)
        assertEquals(IRect(0, 150, 200, 300), Geometry.cropRects(t, NormRect(0f, 0f, 0.5f, 0.5f)).second)
        // exif 6 (needs 90cw) + user 270 cw == identity
        val id = Geometry.build(6, 270, 400, 300)
        assertEquals(400, id.finalW)
        assertEquals(IRect(0, 0, 200, 150), Geometry.cropRects(id, NormRect(0f, 0f, 0.5f, 0.5f)).second)
    }

    @Test fun allOrientationsKeepCropAreaAndStayInBounds() {
        for (o in 1..8) for (rot in listOf(0, 90, 180, 270)) {
            val t = Geometry.build(o, rot, 4000, 3000)
            val crop = NormRect(0.1f, 0.2f, 0.7f, 0.9f)
            val (fr, raw) = Geometry.cropRects(t, crop)
            assertEquals("area o=$o rot=$rot", fr.width.toLong() * fr.height, raw.width.toLong() * raw.height)
            assertTrue(raw.left >= 0 && raw.top >= 0 && raw.right <= 4000 && raw.bottom <= 3000)
        }
    }

    @Test fun invalidCropRejected() {
        val t = Geometry.build(1, 0, 100, 100)
        assertThrows(IllegalArgumentException::class.java) { Geometry.cropRects(t, NormRect(0.5f, 0.5f, 0.5f, 0.6f)) }
        assertThrows(IllegalArgumentException::class.java) { Geometry.cropRects(t, NormRect(Float.NaN, 0f, 1f, 1f)) }
    }

    @Test fun targetSizeNeverUpscalesAndKeepsAspect() {
        assertEquals(1080 to 810, Geometry.targetSize(4000, 3000, 1080))
        assertEquals(810 to 1080, Geometry.targetSize(3000, 4000, 1080))
        assertEquals(800 to 600, Geometry.targetSize(800, 600, 1080))
        assertEquals(4000 to 3000, Geometry.targetSize(4000, 3000, null))
        assertEquals(1080 to 1080, Geometry.targetSize(5000, 5000, 1080))
    }

    @Test fun sampleSizeStaysAtOrAboveTarget() {
        assertEquals(1, Geometry.sampleSize(4000, 3000, 2048, 1536))
        assertEquals(2, Geometry.sampleSize(8160, 6120, 2048, 1536))
        assertEquals(2, Geometry.sampleSize(4000, 3000, 1080, 810))
        assertEquals(4, Geometry.sampleSize(8160, 6120, 1080, 810))
        assertEquals(1, Geometry.sampleSize(100, 100, 100, 100))
    }
}

class CropMathTest {
    @Test fun initialRectHasRequestedPixelAspect() {
        for (c in AspectChoice.entries) {
            val r = c.ratio(4000, 3000) ?: continue
            val rect = CropMath.initial(r, 4000, 3000)
            val aspect = (rect.w * 4000) / (rect.h * 3000)
            assertEquals(c.label, r, aspect, 0.001f)
            assertTrue(rect.l >= 0 && rect.t >= 0 && rect.r <= 1f && rect.b <= 1f)
        }
    }

    @Test fun portraitAspectsOnLandscapeImage() {
        val r = CropMath.initial(9f / 16f, 4000, 3000)
        assertEquals(9f / 16f, (r.w * 4000) / (r.h * 3000), 0.001f)
        assertEquals(1f, r.h, 1e-4f)
    }

    @Test fun moveAndScaleStayInsideImage() {
        var r = CropMath.initial(1f, 4000, 3000)
        r = CropMath.move(r, 5f, -5f)
        assertTrue(r.l >= 0 && r.r <= 1f && r.t >= 0 && r.b <= 1f)
        val s = CropMath.scale(r, 10f)
        assertTrue(s.w <= 1f && s.h <= 1f && s.l >= 0 && s.t >= 0)
        val small = CropMath.scale(r, 0.0001f)
        assertTrue(small.w >= CropMath.MIN_SIDE - 1e-4f || small.h >= CropMath.MIN_SIDE - 1e-4f)
    }

    @Test fun scalePreservesAspect() {
        val r = CropMath.initial(4f / 5f, 4000, 3000)
        val s = CropMath.scale(r, 0.5f)
        assertEquals((r.w * 4000) / (r.h * 3000), (s.w * 4000) / (s.h * 3000), 0.001f)
    }

    @Test fun lockedCornerDragKeepsRatio() {
        val start = NormRect(0.2f, 0.2f, 0.6f, 0.6f)
        val ratio = 16f / 9f
        val r = CropMath.dragCorner(start, 3, 0.9f, 0.7f, ratio, 4000, 3000)
        assertEquals(ratio, (r.w * 4000) / (r.h * 3000), 0.01f)
        assertEquals(0.2f, r.l, 1e-4f); assertEquals(0.2f, r.t, 1e-4f) // anchor stays put
        assertTrue(r.r <= 1f && r.b <= 1f)
    }

    @Test fun lockedCornerDragIsClampedToImage() {
        val r = CropMath.dragCorner(NormRect(0.5f, 0.5f, 0.6f, 0.6f), 3, 5f, 5f, 1f, 4000, 3000)
        assertTrue(r.r <= 1.0001f && r.b <= 1.0001f)
        assertEquals(1f, (r.w * 4000) / (r.h * 3000), 0.01f)
    }

    @Test fun freeCornerDragCanFlipPastAnchor() {
        val r = CropMath.dragCorner(NormRect(0.4f, 0.4f, 0.6f, 0.6f), 3, 0.1f, 0.1f, null, 4000, 3000)
        assertEquals(0.1f, r.l, 1e-4f); assertEquals(0.4f, r.r, 1e-4f)
    }
}

class QualitySearchTest {
    @Test fun findsSmallestPassing() {
        var calls = 0
        val q = QualitySearch.smallestPassing(70, 95, 98) { calls++; it >= 87 }
        assertEquals(87, q); assertTrue("binary search, not linear ($calls calls)", calls <= 7)
    }

    @Test fun extendsAboveCeilingWhenNeeded() {
        assertEquals(97, QualitySearch.smallestPassing(70, 95, 98) { it >= 97 })
    }

    @Test fun returnsNullWhenNothingPasses() {
        assertNull(QualitySearch.smallestPassing(70, 95, 98) { false })
    }

    @Test fun returnsFloorWhenEverythingPasses() {
        assertEquals(70, QualitySearch.smallestPassing(70, 95, 98) { true })
    }

    @Test fun largestFitting() {
        assertEquals(62, QualitySearch.largestFitting(30, 98) { it <= 62 })
        assertNull(QualitySearch.largestFitting(30, 98) { false })
        assertEquals(98, QualitySearch.largestFitting(30, 98) { true })
    }
}

class OptionsTest {
    @Test fun jsonRoundTrip() {
        val o = ProcessOptions(ResizePreset.CUSTOM, 1234, CompressionMode.MAXIMUM, OutputFormat.AUTO, 250_000L, false)
        assertEquals(o, ProcessOptions.fromJson(o.toJson()))
        val same = o.copy(saveTo = SaveLocation.SAME_FOLDER)
        assertEquals(SaveLocation.SAME_FOLDER, ProcessOptions.fromJson(same.toJson()).saveTo)
    }

    @Test fun saveLocationDefaultsToAppFolder() {
        assertEquals(SaveLocation.APP_FOLDER, ProcessOptions().saveTo)
        assertEquals(SaveLocation.APP_FOLDER, ProcessOptions.fromJson("{}").saveTo)
    }

    @Test fun defaultsAreSmallestFileJpegStripGps() {
        val d = ProcessOptions()
        assertEquals(CompressionMode.MAXIMUM, d.mode); assertTrue(d.stripGps); assertEquals(OutputFormat.JPEG, d.format)
    }

    @Test fun presetDimensions() {
        assertEquals(1080, ProcessOptions(preset = ResizePreset.INSTAGRAM).maxDimension)
        assertEquals(2048, ProcessOptions(preset = ResizePreset.FACEBOOK_X).maxDimension)
        assertEquals(1600, ProcessOptions(preset = ResizePreset.WHATSAPP).maxDimension)
        assertNull(ProcessOptions(preset = ResizePreset.ORIGINAL).maxDimension)
        assertEquals(777, ProcessOptions(preset = ResizePreset.CUSTOM, customMaxDim = 777).maxDimension)
    }

    @Test fun garbageJsonFallsBackToDefaults() = assertEquals(ProcessOptions(), ProcessOptions.fromJson("not json"))
}

class SsimTest {
    private fun photoLike(w: Int, h: Int, seed: Int = 1): IntArray {
        val rnd = Random(seed)
        return IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val base = 128 + 60 * Math.sin(x / 23.0) * Math.cos(y / 31.0) + 25 * Math.sin((x + y) / 7.0)
            val v = (base + rnd.nextInt(-6, 7)).toInt().coerceIn(0, 255)
            (255 shl 24) or (v shl 16) or ((v * 9 / 10) shl 8) or (v * 8 / 10)
        }
    }

    @Test fun identicalImagesScoreOne() {
        val a = photoLike(300, 200)
        assertEquals(1.0, Ssim.image(a, a.clone(), 300, 200), 1e-9)
    }

    @Test fun noiseLowersScoreMonotonically() {
        val a = photoLike(300, 200)
        fun noisy(amp: Int): IntArray { val r = Random(9); return IntArray(a.size) { i ->
            val v = ((a[i] shr 16) and 255) + r.nextInt(-amp, amp + 1); val c = v.coerceIn(0, 255); (255 shl 24) or (c shl 16) or (c shl 8) or c } }
        val ref = IntArray(a.size) { val v = (a[it] shr 16) and 255; (255 shl 24) or (v shl 16) or (v shl 8) or v }
        val s5 = Ssim.image(ref, noisy(5), 300, 200); val s20 = Ssim.image(ref, noisy(20), 300, 200); val s60 = Ssim.image(ref, noisy(60), 300, 200)
        assertTrue("$s5 > $s20 > $s60", s5 > s20 && s20 > s60)
        assertTrue(s5 < 1.0 && s5 > 0.5)
    }

    @Test fun differentStructureScoresLow() {
        val a = photoLike(200, 200, 1); val b = IntArray(a.size) { i -> val v = if ((i % 200 / 4 + i / 200 / 4) % 2 == 0) 20 else 230; (255 shl 24) or (v shl 16) or (v shl 8) or v }
        assertTrue(Ssim.image(a, b, 200, 200) < 0.3)
    }

    @Test fun constantBrightnessShiftIsPenalisedButStructureKept() {
        val a = photoLike(200, 200)
        val b = IntArray(a.size) { val v = (((a[it] shr 16) and 255) + 20).coerceAtMost(255); (255 shl 24) or (v shl 16) or (((a[it] shr 8) and 255) + 20).coerceAtMost(255).shl(8) or ((a[it] and 255) + 20).coerceAtMost(255) }
        val s = Ssim.image(a, b, 200, 200)
        assertTrue(s in 0.9..0.9999)
    }

    @Test fun tinyImagesDoNotCrash() {
        val a = IntArray(9) { 0xFF808080.toInt() }
        assertEquals(1.0, Ssim.image(a, a, 3, 3), 1e-9)
        assertEquals(1.0, Ssim.image(IntArray(1), IntArray(1), 1, 1), 1e-9) // nothing to compare -> neutral
    }

    @Test fun tileGridCoversImageAndThinsLargeOnes() {
        val tiles = Ssim.tileRects(1000, 700)
        assertEquals(4, tiles.size)
        assertEquals(1000 * 700, tiles.sumOf { it.width * it.height })
        val big = Ssim.tileRects(8000, 6000)
        assertEquals(Ssim.MAX_TILES, big.size)
        assertTrue(big.all { it.right <= 8000 && it.bottom <= 6000 })
    }

    @Test fun transparentPixelsCompositeOverWhite() {
        assertEquals(255, Ssim.luma(0x00000000))
        assertEquals(0, Ssim.luma(0xFF000000.toInt()))
    }

    private fun qz(v: Int, step: Int) = (v / step * step + step / 2).coerceIn(0, 255)

    /** Progressively coarser quantisation (what lossy codecs do) must give monotonically lower SSIM. */
    @Test fun quantisationLadderIsMonotone() {
        val w = 256; val h = 192; val px = photoLike(w, h, 3)
        var prev = 1.01
        for (step in listOf(2, 4, 8, 16, 32, 64)) {
            val q = IntArray(px.size) { i -> (255 shl 24) or (qz((px[i] shr 16) and 255, step) shl 16) or (qz((px[i] shr 8) and 255, step) shl 8) or qz(px[i] and 255, step) }
            val s = Ssim.image(px, q, w, h)
            assertTrue("step=$step ssim=$s prev=$prev", s < prev); prev = s
        }
        assertTrue(prev < 0.9)
    }

    @Test fun scratchIsReusableAcrossTiles() {
        val a = photoLike(64, 64); val la = IntArray(64 * 64) { Ssim.luma(a[it]) }
        val s = Ssim.Scratch(64, 64)
        val r1 = Ssim.tile(la, la, 64, 64, s).mean; val r2 = Ssim.tile(la, la, 64, 64, s).mean
        assertEquals(r1, r2, 0.0); assertTrue(abs(r1 - 1.0) < 1e-9)
    }

    // ---- Instagram specifics -------------------------------------------------
    @Test fun instagramLimitsWidthNotLongEdge() {
        assertEquals(1080 to 1350, Geometry.targetSizeByWidth(2160, 2700, 1080))   // 4:5 portrait keeps the full 1080 width
        assertEquals(1080 to 720, Geometry.targetSizeByWidth(6000, 4000, 1080))
        assertEquals(800 to 1200, Geometry.targetSizeByWidth(800, 1200, 1080))     // never upscaled
        assertTrue(ProcessOptions(preset = ResizePreset.INSTAGRAM).limitByWidth)
        assertFalse(ProcessOptions(preset = ResizePreset.FACEBOOK_X).limitByWidth)
    }

    @Test fun instagramRatioRange() {
        assertTrue(Geometry.isInstagramRatio(1080, 1350)); assertTrue(Geometry.isInstagramRatio(1080, 1440))
        assertTrue(Geometry.isInstagramRatio(1910, 1000)); assertTrue(Geometry.isInstagramRatio(1000, 1000))
        assertFalse(Geometry.isInstagramRatio(1920, 1000)); assertFalse(Geometry.isInstagramRatio(1080, 1920))
        assertFalse(Geometry.isInstagramRatio(3000, 1000))
    }

    @Test fun gridCanvasIs3x4AndNeverScales() {
        assertEquals(1080 to 1440, Geometry.gridCanvas(1080, 720))     // landscape -> padded top/bottom
        assertEquals(1080 to 1440, Geometry.gridCanvas(1080, 1440))    // already 3:4
        assertEquals(1080 to 1440, Geometry.gridCanvas(1080, 1350))    // 4:5 gets a little top/bottom padding... 
        val (w, h) = Geometry.gridCanvas(1080, 1920)                   // taller than 3:4 -> padded left/right
        assertEquals(1920, h); assertEquals(1440, w)
        for ((iw, ih) in listOf(1080 to 600, 777 to 1001, 1000 to 1000, 640 to 1500)) {
            val (cw, ch) = Geometry.gridCanvas(iw, ih)
            assertTrue(cw >= iw && ch >= ih); assertEquals(0.75, cw.toDouble() / ch, 0.002)
        }
    }

    @Test fun instagramKeepsQualityHigh() {
        assertTrue(ProcessOptions(preset = ResizePreset.INSTAGRAM, mode = CompressionMode.MAXIMUM).qualityFloor >= 92)
        assertEquals(CompressionMode.MAXIMUM.qualityFloor.coerceAtLeast(92), ProcessOptions(preset = ResizePreset.INSTAGRAM).qualityFloor)
        assertEquals(CompressionMode.MAXIMUM.qualityFloor, ProcessOptions(preset = ResizePreset.FACEBOOK_X, mode = CompressionMode.MAXIMUM).qualityFloor)
    }

    @Test fun padGridSurvivesJson() {
        val o = ProcessOptions(preset = ResizePreset.INSTAGRAM, padGrid = true)
        assertTrue(ProcessOptions.fromJson(o.toJson()).padGrid)
        assertFalse(ProcessOptions.fromJson(ProcessOptions().toJson()).padGrid)
    }
}
