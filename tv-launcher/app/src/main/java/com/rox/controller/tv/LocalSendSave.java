package com.rox.controller.tv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Coordinates Save Anywhere choices and delivery of already-verified app-private LocalSend files
 * over authenticated loopback streaming to {@code tvd}. No direct public storage writes.
 */
final class LocalSendSave {
    static final String PRIVATE = "private";
    static final String DOWNLOAD = "download";
    static final String PICTURES = "pictures";
    static final String USB_PREFIX = "usb:";

    enum SaveOutcome {
        PRIVATE,
        SHARED,
        PRIVATE_FALLBACK,
        UNKNOWN_PUBLIC_COMMIT
    }

    interface Sink {
        TvdClient.Result save(String id, String name, long bytes, InputStream in) throws IOException;
    }

    private LocalSendSave() {}

    /**
     * Accepts only strict filesystem UUID formats produced by Android {@code vold}:
     * FAT/exFAT ({@code XXXX-XXXX} hex) or RFC 4122 / GUID ({@code 8-4-4-4-12} hex).
     */
    static boolean isValidUsbUuid(String uuid) {
        if (uuid == null) return false;
        int len = uuid.length();
        if (len == 9) {
            return uuid.charAt(4) == '-' && isHexSpan(uuid, 0, 4) && isHexSpan(uuid, 5, 9);
        }
        if (len == 36) {
            return uuid.charAt(8) == '-'
                    && uuid.charAt(13) == '-'
                    && uuid.charAt(18) == '-'
                    && uuid.charAt(23) == '-'
                    && isHexSpan(uuid, 0, 8)
                    && isHexSpan(uuid, 9, 13)
                    && isHexSpan(uuid, 14, 18)
                    && isHexSpan(uuid, 19, 23)
                    && isHexSpan(uuid, 24, 36);
        }
        return false;
    }

    private static boolean isHexSpan(String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char ch = s.charAt(i);
            boolean hex = (ch >= '0' && ch <= '9')
                    || (ch >= 'a' && ch <= 'f')
                    || (ch >= 'A' && ch <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    static boolean isValidDestinationId(String id) {
        if (PRIVATE.equals(id) || DOWNLOAD.equals(id) || PICTURES.equals(id)) return true;
        return id != null && id.startsWith(USB_PREFIX) && isValidUsbUuid(id.substring(USB_PREFIX.length()));
    }

    static String displayLabel(String id) {
        if (DOWNLOAD.equals(id)) return "Downloads/Rox";
        if (PICTURES.equals(id)) return "Pictures/Rox";
        if (id != null && id.startsWith(USB_PREFIX) && isValidUsbUuid(id.substring(USB_PREFIX.length()))) {
            return "USB " + id.substring(USB_PREFIX.length()) + "/Rox";
        }
        return "App storage";
    }

    static List<String> choices(TvdClient client) {
        List<String> out = new ArrayList<>();
        out.add(PRIVATE);
        if (client == null || !client.isHybridActive()) {
            return Collections.unmodifiableList(out);
        }
        TvdClient.Result res = client.storageDestinations();
        if (res == null || !res.handled || !res.ok || res.body.isEmpty()) {
            return Collections.unmodifiableList(out);
        }
        try {
            JSONObject obj = new JSONObject(res.body);
            if (!Boolean.TRUE.equals(obj.opt("ok"))) return Collections.unmodifiableList(out);
            JSONArray arr = obj.optJSONArray("destinations");
            if (arr != null) {
                for (int i = 0; i < arr.length() && out.size() < 12; i++) {
                    Object raw = arr.opt(i);
                    if (!(raw instanceof String id)) continue;
                    if (!PRIVATE.equals(id) && isValidDestinationId(id) && !out.contains(id)) {
                        out.add(id);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return Collections.unmodifiableList(out);
    }

    static SaveOutcome deliver(LocalSendProtocol.Item item, File privateFile, String destination, Sink sink) {
        if (destination == null || PRIVATE.equals(destination) || !isValidDestinationId(destination)) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.PRIVATE;
        }
        if (sink == null || privateFile == null || !privateFile.isFile() || privateFile.length() != item.size) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.PRIVATE_FALLBACK;
        }
        TvdClient.Result res;
        try (FileInputStream in = new FileInputStream(privateFile)) {
            res = sink.save(destination, item.name, item.size, in);
        } catch (IOException io) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.PRIVATE_FALLBACK;
        }
        if (res == null) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.PRIVATE_FALLBACK;
        }
        if (res.uncertain) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.UNKNOWN_PUBLIC_COMMIT;
        }
        if (!res.handled || !res.ok) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.PRIVATE_FALLBACK;
        }
        try {
            JSONObject obj = new JSONObject(res.body);
            if (!Boolean.TRUE.equals(obj.opt("ok"))) {
                item.displayName = displayLabel(PRIVATE) + "/" + item.name;
                return SaveOutcome.PRIVATE_FALLBACK;
            }
            String dest = obj.optString("destination", "");
            String returnedName = obj.optString("name", "");
            long bytes = obj.optLong("bytes", -1L);
            if (!destination.equals(dest) || bytes != item.size || returnedName.isEmpty()) {
                item.displayName = displayLabel(PRIVATE) + "/" + item.name;
                return SaveOutcome.UNKNOWN_PUBLIC_COMMIT;
            }
            LocalSendProtocol.filenameStrict(returnedName);
            item.displayName = displayLabel(destination) + "/" + returnedName;
            return SaveOutcome.SHARED;
        } catch (Exception bad) {
            item.displayName = displayLabel(PRIVATE) + "/" + item.name;
            return SaveOutcome.UNKNOWN_PUBLIC_COMMIT;
        }
    }

    static String summary(LocalSendProtocol.Batch batch) {
        String destId = batch.destination();
        String destLabel = displayLabel(destId);
        int priv = 0, shared = 0, fallback = 0, unknown = 0;
        for (LocalSendProtocol.Item it : batch.items.values()) {
            SaveOutcome o = it.outcome == null ? SaveOutcome.PRIVATE : it.outcome;
            switch (o) {
                case PRIVATE -> priv++;
                case SHARED -> shared++;
                case PRIVATE_FALLBACK -> fallback++;
                case UNKNOWN_PUBLIC_COMMIT -> unknown++;
            }
        }
        int total = batch.items.size();
        if (unknown > 0) {
            return "Saved in app storage. Check " + destLabel + " for another copy.";
        }
        if (fallback > 0 && shared == 0) {
            return (destId.startsWith(USB_PREFIX) ? "USB removed" : "Shared folder unavailable")
                    + " · Saved in app storage";
        }
        if (fallback > 0) {
            return shared + " in " + destLabel + " · " + fallback + " in app storage";
        }
        if (shared == total) {
            return "Saved in " + destLabel;
        }
        if (priv == total) {
            return "Saved in app storage";
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (shared > 0) counts.put(destLabel, shared);
        if (priv > 0) counts.put("App storage", priv);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(e.getValue()).append(" in ").append(e.getKey());
        }
        return sb.toString();
    }
}
