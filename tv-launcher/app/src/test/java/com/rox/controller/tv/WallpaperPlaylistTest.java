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

    @Test public void emptyOwnHasOneBuiltInFallback() {
        assertEquals(Collections.singletonList(ALPINE),
                WallpaperPlaylist.build("own", Collections.emptyList()));
    }

    @Test public void stockIgnoresTheAlbumAndMixedFallsBackWhenEmpty() {
        List<WallpaperPlaylist.Scene> stock = Arrays.asList(ALPINE, DUNES, COAST);
        assertEquals(stock, WallpaperPlaylist.build("stock", album));
        assertEquals(stock, WallpaperPlaylist.build("stock", Collections.emptyList()));
        assertEquals(stock, WallpaperPlaylist.build("mixed", Collections.emptyList()));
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
