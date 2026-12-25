package com.rox.controller;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.regex.Pattern;

/** Only the exact, unencoded path produced by the report writer is accepted. */
final class ReportFiles {
    private static final Pattern NAME = Pattern.compile("report-[0-9a-f]{32}\\.(?:txt|png)");
    private static final long TTL_MS = 60 * 60 * 1000L;

    private ReportFiles() {}

    private static File directory(File cache) throws IOException {
        if (cache == null) throw new IOException("Missing cache");
        File dir = new File(cache.getCanonicalFile(), "bug_reports");
        if (Files.isSymbolicLink(dir.toPath()) || !dir.equals(dir.getCanonicalFile())) {
            throw new IOException("Invalid report directory");
        }
        return dir;
    }

    static File resolve(File cache, String encodedPath) throws IOException {
        if (encodedPath == null || !encodedPath.startsWith("/")
                || !NAME.matcher(encodedPath.substring(1)).matches()) {
            throw new IOException("Invalid report name");
        }
        File dir = directory(cache);
        File file = new File(dir, encodedPath.substring(1));
        File canonical = file.getCanonicalFile();
        if (Files.isSymbolicLink(file.toPath()) || !canonical.getParentFile().equals(dir)
                || !file.equals(canonical)) {
            throw new IOException("Invalid report path");
        }
        return canonical;
    }

    static File create(File cache, String name) throws IOException {
        File file = resolve(cache, "/" + name);
        Files.createDirectories(file.getParentFile().toPath());
        return Files.createFile(file.toPath()).toFile();
    }

    static boolean expired(File file, long now) {
        long age = now - file.lastModified();
        return age < 0 || age >= TTL_MS;
    }

    static void prune(File cache) {
        try {
            File[] files = directory(cache).listFiles();
            if (files == null) return;
            long now = System.currentTimeMillis();
            for (File file : files) {
                if (NAME.matcher(file.getName()).matches() && !Files.isSymbolicLink(file.toPath())
                        && file.isFile() && expired(file, now)) file.delete();
            }
        } catch (IOException | SecurityException ignored) {
            // Cache unavailable; never fall back to a different location.
        }
    }
}
