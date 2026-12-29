package com.rox.controller.tv;

import org.junit.Test;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.rox.controller.tv.WallpaperPlaylist.Scene.*;
import static org.junit.Assert.assertEquals;

public class WallpaperPlaylistTest {
    private final File first = new File("1.jpg");
    private final File second = new File("2.jpg");
    private final List<File> album = Arrays.asList(first, second);

    @Test public void ownUsesOnlyUploadedPhotosInOrder() {
        assertEquals(album, WallpaperPlaylist.build("own", album));
    }

    @Test public void emptyOwnAndEmptyMixedFallBackToRox() {
        assertEquals(Collections.singletonList(ROX),
                WallpaperPlaylist.build("own", Collections.emptyList()));
        assertEquals(Collections.singletonList(ROX),
                WallpaperPlaylist.build("mixed", Collections.emptyList()));
    }

    @Test public void stockIgnoresTheAlbumAndExplicitRoxOverridesAlbum() {
        List<WallpaperPlaylist.Scene> stock = Arrays.asList(ALPINE, DUNES, COAST);
        assertEquals(stock, WallpaperPlaylist.build("stock", album));
        assertEquals(stock, WallpaperPlaylist.build("stock", Collections.emptyList()));
        assertEquals(Collections.singletonList(ROX), WallpaperPlaylist.build("rox", album));
        assertEquals(Collections.singletonList(ROX), WallpaperPlaylist.build("rox", Collections.emptyList()));
        assertEquals(Arrays.asList(ALPINE, DUNES, COAST), Arrays.asList(WallpaperPlaylist.STOCK_SCENES));
        // Explicit show switches only stock/rox to mixed, preserving own/mixed
        assertEquals("mixed", WallpaperPlaylist.nextModeForExplicitShow("rox"));
        assertEquals("mixed", WallpaperPlaylist.nextModeForExplicitShow("stock"));
        assertEquals("own", WallpaperPlaylist.nextModeForExplicitShow("own"));
        assertEquals("mixed", WallpaperPlaylist.nextModeForExplicitShow("mixed"));
        // Pause defers explicit photo consumption until Home resumes with fresh mode.
        assertEquals(true, WallpaperPlaylist.shouldDeferChange(false));
        assertEquals(false, WallpaperPlaylist.shouldDeferChange(true));
    }

    @Test public void mixedAlternatesWithoutDroppingStockWhenTheAlbumIsShort() {
        assertEquals(Arrays.asList(first, ALPINE, second, DUNES, first, COAST),
                WallpaperPlaylist.build("mixed", album));
    }

    @Test public void mixedCyclesStockWithoutDroppingPhotosWhenTheAlbumIsLong() {
        File third = new File("3.jpg"), fourth = new File("4.jpg");
        List<File> longer = Arrays.asList(first, second, third, fourth);
        assertEquals(Arrays.asList(first, ALPINE, second, DUNES, third, COAST, fourth, ALPINE),
                WallpaperPlaylist.build("mixed", longer));
    }

    @Test public void unknownAndMissingModeBehaveLikeMixed() {
        List<Object> mixed = WallpaperPlaylist.build("mixed", album);
        assertEquals(mixed, WallpaperPlaylist.build(null, album));
        assertEquals(mixed, WallpaperPlaylist.build("unknown", album));
    }
}
