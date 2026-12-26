package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.provider.Picture;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class PictureCacheTest {

    @Test
    void aPictureComesBackByItsIdAndAnUnknownIdIsNull() {
        PictureCache cache = new PictureCache();
        Picture picture = new Picture("image/png", new byte[] {1, 2});
        cache.put("a", picture);

        assertSame(picture, cache.get("a"));
        assertNull(cache.get("b"));
    }

    @Test
    void thePictureFirstPutUnderAnIdIsTheOneKept() {
        PictureCache cache = new PictureCache();
        Picture first = new Picture("image/png", new byte[] {1});
        cache.put("a", first);
        cache.put("a", new Picture("image/png", new byte[] {2}));

        assertSame(first, cache.get("a"));
    }

    @Test
    void nullAndBlankIdsAndNullPicturesAreIgnored() {
        PictureCache cache = new PictureCache();
        Picture picture = new Picture("image/png", new byte[] {1, 2, 3});
        cache.put(null, picture);
        cache.put("", picture);
        cache.put("   ", picture);
        cache.put("a", null);

        assertEquals(0, cache.size());
        assertEquals(0L, cache.totalBytes());
        assertNull(cache.get(null));
        assertNull(cache.get("a"));
    }

    @Test
    void duplicatePutDoesNotDoubleSizeOrTotalBytes() {
        PictureCache cache = new PictureCache();
        Picture first = new Picture("image/png", new byte[] {1, 2, 3});
        cache.put("a", first);
        cache.put("a", new Picture("image/png", new byte[] {4, 5, 6, 7, 8}));

        assertEquals(1, cache.size());
        assertEquals(3L, cache.totalBytes());
        assertSame(first, cache.get("a"));
    }

    @Test
    void retainDropsUnlistedEntriesAndReportsRemovedCountAndUpdatedBytes() {
        PictureCache cache = new PictureCache();
        Picture a = new Picture("image/png", new byte[] {1, 2});
        Picture b = new Picture("image/png", new byte[] {3, 4, 5});
        Picture c = new Picture("image/jpeg", new byte[] {6});
        cache.put("a", a);
        cache.put("b", b);
        cache.put("c", c);

        assertEquals(3, cache.size());
        assertEquals(6L, cache.totalBytes());

        int removed = cache.retain(Set.of("b", "missing"));
        assertEquals(2, removed);
        assertEquals(1, cache.size());
        assertEquals(3L, cache.totalBytes());
        assertNull(cache.get("a"));
        assertSame(b, cache.get("b"));
        assertNull(cache.get("c"));

        assertEquals(1, cache.retain(null));
        assertEquals(0, cache.size());
        assertEquals(0L, cache.totalBytes());
    }

    @Test
    void clearEmptiesCacheAndResetsCounts() {
        PictureCache cache = new PictureCache();
        cache.put("a", new Picture("image/png", new byte[] {1, 2, 3, 4}));
        cache.put("b", new Picture("image/jpeg", new byte[] {5, 6}));

        cache.clear();
        assertEquals(0, cache.size());
        assertEquals(0L, cache.totalBytes());
        assertNull(cache.get("a"));
        assertNull(cache.get("b"));
    }

    @Test
    void snapshotIsIsolatedFromSubsequentPutRetainAndClear() {
        PictureCache cache = new PictureCache();
        Picture a = new Picture("image/png", new byte[] {1, 2});
        Picture b = new Picture("image/png", new byte[] {3, 4, 5});
        cache.put("a", a);
        cache.put("b", b);

        var snap = cache.snapshot();
        cache.put("c", new Picture("image/png", new byte[] {6}));
        cache.retain(Set.of("b"));

        assertSame(a, snap.get("a"));
        assertSame(b, snap.get("b"));
        assertNull(snap.get("c"));
        assertNull(snap.get(null));

        cache.clear();
        assertSame(a, snap.get("a"));
        assertSame(b, snap.get("b"));
        assertEquals(0, cache.size());
    }
}
