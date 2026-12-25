package com.rox.controller;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class ReportFilesTest {
    @Rule public final TemporaryFolder cache = new TemporaryFolder();
    private static final String BASE = "report-0123456789abcdef0123456789abcdef";

    @Test public void acceptsOnlyGeneratedPathsInsideCache() throws Exception {
        for (String ext : new String[]{".txt", ".png"}) {
            File file = ReportFiles.create(cache.getRoot(), BASE + ext);
            assertEquals(file, ReportFiles.resolve(cache.getRoot(), "/" + BASE + ext));
            assertEquals(new File(cache.getRoot(), "bug_reports").getCanonicalFile(), file.getParentFile());
            assertThrows(IOException.class, () -> ReportFiles.create(cache.getRoot(), BASE + ext));
        }
    }

    @Test public void rejectsTraversalEmptySegmentsEncodingAndWrongNames() {
        String name = BASE + ".txt";
        for (String path : new String[]{null, "", "/", name, "//" + name, "/../" + name, "/%2e%2e/" + name,
                "/%2E%2E%2F" + name, "/sub/" + name, "/sub//" + name, "/..\\" + name, "/" + name + "/",
                "/other.txt", "/report.png", "/" + BASE + ".apk", "/" + name + ".png", "/" + name + "%00"}) {
            assertThrows(IOException.class, () -> ReportFiles.resolve(cache.getRoot(), path));
        }
    }

    @Test public void rejectsSymlinksEvenToOtherReportsAndLinkedDirectories() throws Exception {
        File file = ReportFiles.create(cache.getRoot(), BASE + ".txt");
        File link = new File(file.getParentFile(), BASE + ".png");
        Files.createSymbolicLink(link.toPath(), file.toPath());
        assertThrows(IOException.class, () -> ReportFiles.resolve(cache.getRoot(), "/" + link.getName()));
        File other = cache.newFolder("other");
        Files.createSymbolicLink(new File(other, "bug_reports").toPath(), file.getParentFile().toPath());
        assertThrows(IOException.class, () -> ReportFiles.resolve(other, "/" + file.getName()));
    }

    @Test public void pruningKeepsCurrentGrantsAndUnrelatedFiles() throws Exception {
        File stale = ReportFiles.create(cache.getRoot(), BASE + ".txt");
        File fresh = ReportFiles.create(cache.getRoot(), BASE + ".png");
        File other = new File(stale.getParentFile(), "unrelated");
        assertTrue(other.createNewFile());
        assertTrue(stale.setLastModified(1));
        assertTrue(other.setLastModified(1));
        ReportFiles.prune(cache.getRoot());
        assertFalse(stale.exists());
        assertTrue(fresh.exists());
        assertTrue(other.exists());
    }
}
