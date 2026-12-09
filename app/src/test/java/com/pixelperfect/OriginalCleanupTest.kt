package com.pixelperfect

import com.pixelperfect.data.CleanupReason
import com.pixelperfect.data.LOCAL_PICKER_PROVIDER
import com.pixelperfect.data.MappingKind
import com.pixelperfect.data.StoreRow
import com.pixelperfect.data.identityVerdict
import com.pixelperfect.data.mediaIdOf
import com.pixelperfect.data.orderedReasons
import com.pixelperfect.data.pickerProviderOf
import com.pixelperfect.data.sameMedia
import org.junit.Assert.*
import org.junit.Test

class OriginalCleanupTest {
    @Test fun sameMedia_requiresEqualPositiveSize() {
        assertTrue(sameMedia(1000, 1000, "IMG_1.jpg", "IMG_1.jpg"))
        assertFalse(sameMedia(1000, 1001, "IMG_1.jpg", "IMG_1.jpg"))
        assertFalse(sameMedia(0, 0, "IMG_1.jpg", "IMG_1.jpg"))
        assertFalse(sameMedia(-1, -1, null, null))
    }

    @Test fun sameMedia_nameIgnoresCaseOnlyWhenKnown() {
        assertTrue(sameMedia(5, 5, "img_1.JPG", "IMG_1.jpg"))
        assertFalse(sameMedia(5, 5, "IMG_1.jpg", "IMG_2.jpg"))
        assertFalse(sameMedia(5, 5, "IMG_1.jpg", null))
        assertTrue(sameMedia(5, 5, "", "anything.jpg"))
        assertTrue(sameMedia(5, 5, null, null))
    }

    @Test fun verdict_rowMustMatch() {
        assertNull(identityVerdict(StoreRow("a.jpg", 10), 10, "a.jpg", MappingKind.PICKER_ID, false))
        assertEquals(CleanupReason.MISMATCH, identityVerdict(StoreRow("b.jpg", 10), 10, "a.jpg", MappingKind.DIRECT, true))
        assertEquals(CleanupReason.MISMATCH, identityVerdict(StoreRow("a.jpg", 11), 10, "a.jpg", MappingKind.OS_RESOLVED, true))
    }

    @Test fun verdict_withoutRow_onlyStrongReadableMappings() {
        assertEquals(CleanupReason.UNVERIFIED, identityVerdict(null, 10, "a.jpg", MappingKind.PICKER_ID, true))
        assertNull(identityVerdict(null, 10, "a.jpg", MappingKind.DIRECT, true))
        assertNull(identityVerdict(null, 10, "a.jpg", MappingKind.OS_RESOLVED, true))
        assertEquals(CleanupReason.UNVERIFIED, identityVerdict(null, 10, "a.jpg", MappingKind.DIRECT, false))
    }

    @Test fun pickerProvider_parsesLocalAndCloud() {
        assertEquals(LOCAL_PICKER_PROVIDER, pickerProviderOf("content://media/picker/0/com.android.providers.media.photopicker/media/1000000034"))
        assertEquals(LOCAL_PICKER_PROVIDER, pickerProviderOf("content://media/picker_get_content/0/com.android.providers.media.photopicker/media/42"))
        assertEquals("com.google.android.apps.photos.cloudpicker", pickerProviderOf("content://media/picker/0/com.google.android.apps.photos.cloudpicker/media/123"))
        assertNull(pickerProviderOf("content://media/external/images/media/12"))
        assertNull(pickerProviderOf("content://com.example.provider/picker/0/x/media/1"))
    }

    @Test fun mediaId_onlyForDirectMediaUris() {
        assertEquals(12L, mediaIdOf("content://media/external/images/media/12"))
        assertEquals(12L, mediaIdOf("content://media/external_primary/images/media/12?x=1"))
        assertNull(mediaIdOf("content://media/picker/0/com.android.providers.media.photopicker/media/12"))
        assertNull(mediaIdOf("content://com.android.providers.media.documents/document/image%3A12"))
        assertNull(mediaIdOf("content://media/external/images/media"))
    }

    @Test fun reasons_mostFrequentFirst_stableOnTies() {
        val m = linkedMapOf("a" to 1, "b" to 3, "c" to 1)
        assertEquals(listOf("b", "a", "c"), orderedReasons(m))
    }
}
