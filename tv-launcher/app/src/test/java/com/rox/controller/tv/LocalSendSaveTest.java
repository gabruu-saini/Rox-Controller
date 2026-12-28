package com.rox.controller.tv;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.rox.controller.tv.LocalSendProtocol.*;
import static org.junit.Assert.*;

public class LocalSendSaveTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static Batch sampleBatch() throws Exception {
        JSONObject req = new JSONObject()
                .put("info", new JSONObject().put("alias", "Phone"))
                .put("files", new JSONObject()
                        .put("1", new JSONObject().put("id", "1").put("fileName", "photo.jpg").put("size", 3).put("sha256", JSONObject.NULL))
                        .put("2", new JSONObject().put("id", "2").put("fileName", "clip.mp4").put("size", 4).put("sha256", JSONObject.NULL)));
        return new Batch(req, "peer");
    }

    @Test public void strictUsbUuidValidationAcceptsOnlyFatOrRfc4122Formats() {
        for (String ok : new String[]{
                "ABCD-1234",
                "0a1b-2c3d",
                "DEAD-BEEF",
                "12345678-9abc-def0-1234-56789abcdef0",
                "550E8400-E29B-41D4-A716-446655440000"
        }) {
            assertTrue("Expected valid UUID: " + ok, LocalSendSave.isValidUsbUuid(ok));
        }
        for (String bad : new String[]{
                null,
                "",
                "emulated",
                "self",
                "abcd-efgh",
                "my-usb-1",
                "ABCD1234",
                "ABCD-123",
                "ABCD-12345",
                "12345678-9abc-def0-1234-56789abcdef",
                "12345678_9abc_def0_1234_56789abcdef0",
                "12345678-9abc-def0-1234-56789abcdefg",
                "../ABCD-1234",
                "ABCD-1234\n"
        }) {
            assertFalse("Expected invalid UUID: " + bad, LocalSendSave.isValidUsbUuid(bad));
        }
    }

    @Test public void choicesAlwaysStartWithPrivateAndFilterInvalidUsb() {
        assertEquals(Collections.singletonList("private"), LocalSendSave.choices(null));

        TvdClient client = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200,
                        "{\"ok\":true,\"daemon\":\"tvd\",\"homeWatchdog\":false,\"storageSave\":true}");
            }
            return new TvdClient.HttpResp(200,
                    "{\"ok\":true,\"destinations\":[\"download\",\"pictures\",\"usb:ABCD-1234\",\"usb:550E8400-E29B-41D4-A716-446655440000\",\"usb:abcd-efgh\",\"usb:my-usb-1\",\"usb:emulated\",\"usb:../evil\"]}");
        }, 0);
        client.setHybridActive(true);
        assertEquals(Arrays.asList(
                "private",
                "download",
                "pictures",
                "usb:ABCD-1234",
                "usb:550E8400-E29B-41D4-A716-446655440000"),
                LocalSendSave.choices(client));
    }

    @Test public void deliverCoversPrivateSharedFallbackAndUncertain() throws Exception {
        File f = tmp.newFile("photo.jpg");
        Files.write(f.toPath(), new byte[]{10, 20, 30});
        Batch b = sampleBatch();
        Item item = b.items.get("1");

        // Private skips sink entirely.
        assertEquals(LocalSendSave.SaveOutcome.PRIVATE,
                LocalSendSave.deliver(item, f, "private", (id, name, bytes, in) -> {
                    throw new AssertionError("should not call sink");
                }));

        // Shared validates exact bytes & returned basename.
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        LocalSendSave.SaveOutcome shared = LocalSendSave.deliver(item, f, "download", (id, name, bytes, in) -> {
            byte[] buf = new byte[16];
            for (int n; (n = in.read(buf)) > 0; ) captured.write(buf, 0, n);
            return new TvdClient.Result(true, true, 200,
                    "{\"ok\":true,\"destination\":\"download\",\"name\":\"1-photo.jpg\",\"bytes\":3}");
        });
        assertEquals(LocalSendSave.SaveOutcome.SHARED, shared);
        assertArrayEquals(new byte[]{10, 20, 30}, captured.toByteArray());
        assertEquals("Downloads/Rox/1-photo.jpg", item.displayName);

        // Busy/409/IO error falls back safely to private.
        assertEquals(LocalSendSave.SaveOutcome.PRIVATE_FALLBACK,
                LocalSendSave.deliver(item, f, "download", (id, name, bytes, in) ->
                        new TvdClient.Result(true, false, 429, "{\"ok\":false,\"error\":\"busy\"}")));
        assertEquals(LocalSendSave.SaveOutcome.PRIVATE_FALLBACK,
                LocalSendSave.deliver(item, f, "usb:ABCD-1234", (id, name, bytes, in) -> {
                    throw new IOException("reset");
                }));

        // Lost ACK marks UNKNOWN_PUBLIC_COMMIT.
        assertEquals(LocalSendSave.SaveOutcome.UNKNOWN_PUBLIC_COMMIT,
                LocalSendSave.deliver(item, f, "download", (id, name, bytes, in) -> TvdClient.Result.uncertain()));
    }

    @Test public void summaryReportsMixedAndFallbackOutcomesClearly() throws Exception {
        Batch b = sampleBatch();
        b.decide(true, "download");
        b.finishItem(b.items.get("1"), LocalSendSave.SaveOutcome.SHARED);
        b.finishItem(b.items.get("2"), LocalSendSave.SaveOutcome.PRIVATE_FALLBACK);
        assertEquals("1 in Downloads/Rox · 1 in app storage", LocalSendSave.summary(b));

        Batch u = sampleBatch();
        u.decide(true, "usb:ABCD-1234");
        u.finishItem(u.items.get("1"), LocalSendSave.SaveOutcome.PRIVATE_FALLBACK);
        u.finishItem(u.items.get("2"), LocalSendSave.SaveOutcome.PRIVATE_FALLBACK);
        assertEquals("USB removed · Saved in app storage", LocalSendSave.summary(u));

        Batch unk = sampleBatch();
        unk.decide(true, "pictures");
        unk.finishItem(unk.items.get("1"), LocalSendSave.SaveOutcome.UNKNOWN_PUBLIC_COMMIT);
        unk.finishItem(unk.items.get("2"), LocalSendSave.SaveOutcome.PRIVATE);
        assertEquals("Saved in app storage. Check Pictures/Rox for another copy.", LocalSendSave.summary(unk));
    }
}
