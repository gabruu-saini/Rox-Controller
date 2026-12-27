package com.rox.controller.tv;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

/** Wire values and the single, explicitly approved batch. No Android dependencies. */
final class LocalSendProtocol {
    static final int PORT = 53317;
    static final String GROUP = "224.0.0.167";
    static final String BASE = "/api/localsend/v2/";
    static final long RESERVE = 128L * 1024 * 1024;
    static final long MAX_FILE_BYTES = 512L * 1024 * 1024;
    static final long MAX_BATCH_BYTES = 1024L * 1024 * 1024;
    static final long IDLE_MS = 300_000;
    static final long GRACE_MS = 3_000;

    static JSONObject info(String alias, String fingerprint) throws JSONException {
        return new JSONObject().put("alias", alias).put("version", "2.1")
                .put("deviceModel", "Rox TV").put("deviceType", "headless")
                .put("fingerprint", fingerprint).put("port", PORT)
                .put("protocol", "http").put("download", false);
    }

    static JSONObject announcement(String alias, String fingerprint, boolean announce) throws JSONException {
        return info(alias, fingerprint).put("announce", announce);
    }

    static boolean wantsReply(JSONObject packet, String self) {
        String id = packet.optString("fingerprint", "");
        return Boolean.TRUE.equals(packet.opt("announce")) && !id.isEmpty() && !self.equals(id);
    }

    static boolean fits(long size, long available) {
        return size >= 0 && available >= RESERVE && size <= available - RESERVE;
    }

    static String filename(String raw) {
        if (raw == null || raw.isEmpty() || raw.getBytes(StandardCharsets.UTF_8).length > 200
                || raw.startsWith("/") || raw.startsWith("\\") || raw.matches("^[a-zA-Z]:.*")
                || unsafe(raw)) throw new IllegalArgumentException();
        String[] segments = raw.replace('\\', '/').split("/", -1);
        for (String part : segments) {
            String clean = part.trim();
            if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) throw new IllegalArgumentException();
        }
        String name = segments[segments.length - 1].trim().replaceAll("[:*?\"<>|]", "_");
        return filenameStrict(name);
    }

    static String filenameStrict(String raw) {
        if (raw == null || raw.isEmpty() || unsafe(raw)) throw new IllegalArgumentException();
        String nfc = Normalizer.normalize(raw, Normalizer.Form.NFC);
        if (nfc.isEmpty() || nfc.getBytes(StandardCharsets.UTF_8).length > 200) {
            throw new IllegalArgumentException();
        }
        if (nfc.equals(".") || nfc.equals("..") || nfc.startsWith(".") || nfc.contains("..")
                || nfc.endsWith(".") || nfc.endsWith(" ")) {
            throw new IllegalArgumentException();
        }
        if (nfc.length() >= 2 && Character.isLetter(nfc.charAt(0)) && nfc.charAt(1) == ':') {
            throw new IllegalArgumentException();
        }
        String lower = nfc.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e") || lower.contains("%00")) {
            throw new IllegalArgumentException();
        }
        for (int i = 0; i < nfc.length(); i++) {
            char ch = nfc.charAt(i);
            if (ch == '/' || ch == '\\' || ch == '<' || ch == '>' || ch == ':' || ch == '"'
                    || ch == '|' || ch == '?' || ch == '*') {
                throw new IllegalArgumentException();
            }
        }
        return nfc;
    }

    private static boolean unsafe(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isSurrogate(ch)) {
                if (Character.isHighSurrogate(ch) && i + 1 < s.length()
                        && Character.isLowSurrogate(s.charAt(i + 1))) {
                    i++;
                    continue;
                }
                return true;
            }
            if (Character.isISOControl(ch) || Character.getType(ch) == Character.FORMAT
                    || ch == '\u2028' || ch == '\u2029') return true;
        }
        return false;
    }

    static final class Item {
        final String name, id, digest;
        final long size;
        private final String ticket = UUID.randomUUID().toString();
        private boolean claimed;
        File saved;
        LocalSendSave.SaveOutcome outcome;
        String displayName;

        Item(String key, JSONObject json) throws JSONException {
            if (key.isEmpty() || key.length() > 128 || unsafe(key) || !key.equals(json.opt("id"))
                    || !(json.opt("fileName") instanceof String)) throw new IllegalArgumentException();
            id = key;
            name = filename(json.getString("fileName"));
            Object raw = json.opt("size");
            if (!(raw instanceof Integer || raw instanceof Long)) throw new IllegalArgumentException();
            size = ((Number) raw).longValue();
            if (size < 0 || size > MAX_FILE_BYTES) throw new IllegalArgumentException();
            digest = json.isNull("sha256") ? "" : json.getString("sha256");
            if (!digest.isEmpty() && !digest.matches("[0-9A-Fa-f]{64}")) throw new IllegalArgumentException();
        }

        boolean image() {
            String lower = name.toLowerCase(Locale.ROOT);
            return lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                    || lower.endsWith(".png") || lower.endsWith(".webp");
        }
    }

    static final class Batch {
        final String alias;
        final Map<String, Item> items = new LinkedHashMap<>();
        final long total;
        private final String peer, session = UUID.randomUUID().toString();
        private final List<File> partials = new ArrayList<>();
        final CountDownLatch decision = new CountDownLatch(1);
        private boolean approved, cancelled;
        private String destination = LocalSendSave.PRIVATE;
        private int completed;

        Batch(JSONObject request, String peer) throws JSONException {
            this.peer = peer;
            Object sender = request.getJSONObject("info").opt("alias");
            if (!(sender instanceof String name) || name.trim().isEmpty() || name.length() > 80
                    || unsafe(name)) throw new IllegalArgumentException();
            alias = name.trim();
            JSONObject files = request.getJSONObject("files");
            if (files.length() < 1 || files.length() > 100) throw new IllegalArgumentException();
            long sum = 0;
            for (Iterator<String> it = files.keys(); it.hasNext();) {
                String id = it.next();
                Item item = new Item(id, files.getJSONObject(id));
                if (item.size > MAX_BATCH_BYTES - sum) throw new IllegalArgumentException();
                sum += item.size;
                items.put(id, item);
            }
            total = sum;
        }

        synchronized void decide(boolean accept) {
            decide(accept, LocalSendSave.PRIVATE);
        }

        synchronized void decide(boolean accept, String chosenDestination) {
            if (decision.getCount() != 0) {
                approved = accept;
                destination = (accept && LocalSendSave.isValidDestinationId(chosenDestination))
                        ? chosenDestination : LocalSendSave.PRIVATE;
                decision.countDown();
            }
        }

        synchronized String destination() {
            return destination;
        }

        synchronized JSONObject response() throws JSONException {
            if (!approved || cancelled) return null;
            JSONObject files = new JSONObject();
            for (Item item : items.values()) files.put(item.id, item.ticket);
            return new JSONObject().put("sessionId", session).put("files", files);
        }

        synchronized boolean matches(String address, String id) {
            return approved && !cancelled && peer.equals(address) && same(session, id);
        }

        synchronized Item claim(String address, String id, String key, String ticket) {
            Item item = items.get(key);
            if (!matches(address, id) || item == null || item.claimed || !same(item.ticket, ticket)) return null;
            item.claimed = true;
            return item;
        }

        private static boolean same(String a, String b) {
            return b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                    b.getBytes(StandardCharsets.UTF_8));
        }

        synchronized File begin(File dir) throws java.io.IOException {
            if (cancelled) throw new java.io.IOException();
            File temp = File.createTempFile(".rox-", ".part", dir);
            partials.add(temp);
            return temp;
        }

        synchronized java.io.FileOutputStream open(File temp) throws java.io.IOException {
            if (cancelled || !partials.contains(temp)) throw new java.io.IOException();
            return new java.io.FileOutputStream(temp);
        }

        synchronized File commitLocal(File temp, Item item) throws java.io.IOException {
            return commitLocalTo(temp, item, temp.getParentFile());
        }

        synchronized File commitLocalTo(File temp, Item item, File targetDir) throws java.io.IOException {
            if (cancelled || !partials.contains(temp) || temp.length() != item.size) throw new java.io.IOException();
            if (targetDir == null || (!targetDir.isDirectory() && !targetDir.mkdirs())) {
                throw new java.io.IOException();
            }
            File dest = allocateUnique(targetDir, item.name);
            // Non-clobbering move: reserve slot with createNewFile? On same FS we try rename after deleting placeholder or link.
            // Using Os.link on Android is done in LocalSendReceiver; here avoid overwriting existing files.
            if (dest.exists()) throw new java.io.IOException();
            if (!temp.renameTo(dest)) throw new java.io.IOException();
            partials.remove(temp);
            item.saved = dest;
            return dest;
        }

        static File allocateUnique(File dir, String base) throws java.io.IOException {
            for (int n = 0; n <= 999; n++) {
                String candidate = n == 0 ? base : (n + "-" + base);
                File f = new File(dir, candidate);
                if (!f.exists()) return f;
            }
            throw new java.io.IOException("suffix exhausted");
        }

        synchronized boolean commit(File temp, Item item) throws java.io.IOException {
            commitLocal(temp, item);
            return finishItem(item, LocalSendSave.SaveOutcome.PRIVATE);
        }

        synchronized boolean finishItem(Item item, LocalSendSave.SaveOutcome outcome) {
            if (item == null || item.outcome != null) return false;
            item.outcome = outcome == null ? LocalSendSave.SaveOutcome.PRIVATE : outcome;
            if (item.displayName == null) {
                item.displayName = LocalSendSave.displayLabel(LocalSendSave.PRIVATE) + "/" + item.name;
            }
            return ++completed == items.size();
        }

        synchronized void trackPartial(File temp) {
            if (temp != null && !partials.contains(temp)) partials.add(temp);
        }

        synchronized void removePartial(File temp) {
            partials.remove(temp);
        }

        synchronized boolean isCancelled() {
            return cancelled;
        }

        synchronized void cancel() {
            cancelled = true;
            decision.countDown();
            for (File f : partials) f.delete();
            partials.clear();
        }
    }

    private LocalSendProtocol() {}
}
