package com.rox.controller.tv;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static com.rox.controller.tv.LocalSendProtocol.*;
import static org.junit.Assert.*;

public class LocalSendTest {
    @Rule public TemporaryFolder storage = new TemporaryFolder();

    private static JSONObject file(String id, long bytes) throws Exception {
        return new JSONObject().put("id", id).put("fileName", "family/photo.jpg")
                .put("size", bytes).put("fileType", "image/jpeg").put("sha256", JSONObject.NULL);
    }

    private static JSONObject offer() throws Exception {
        return new JSONObject().put("info", new JSONObject().put("alias", "Laptop"))
                .put("files", new JSONObject().put("a", file("a", 3)).put("b", file("b", 1)));
    }

    @Test public void announcesHttpAndOnlyRepliesToOtherRequests() throws Exception {
        JSONObject a = announcement("Living Room TV", "tv", true);
        assertEquals("Living Room TV", a.getString("alias"));
        assertEquals(53317, a.getInt("port"));
        assertEquals("2.1", a.getString("version"));
        assertEquals("http", a.getString("protocol"));
        assertFalse(a.getBoolean("download"));
        assertFalse(wantsReply(a, "tv"));
        assertTrue(wantsReply(a, "other"));
        assertFalse(wantsReply(announcement("TV", "tv", false), "other"));
        assertFalse(wantsReply(new JSONObject(), "tv"));
    }

    @Test public void prepareSumsAndFlattens() throws Exception {
        Batch b = new Batch(offer(), "sender");
        assertEquals("Laptop", b.alias);
        assertEquals(2, b.items.size());
        assertEquals(4L, b.total);
        assertEquals("photo.jpg", b.items.get("a").name);
        assertTrue(b.items.get("a").image());
        assertNull(b.response());
    }

    @Test public void rejectsPathsAndMisleadingNames() {
        for (String name : new String[]{"", "/", " ", "../x", "/x", "a/../b", "a/ .. /b", "..\\x",
                "\\\\server\\file", "C:\\temp\\a", "z:/x", "a//b", "a/", ".hidden", "a\0b",
                "a\nb", "x\u202Egpj", "pic\u007F.jpg", "a".repeat(201)}) {
            assertThrows(IllegalArgumentException.class, () -> filename(name));
        }
        assertEquals("lake_1_.png", filename("summer\\lake:1?.png"));
        assertEquals("月.jpg", filename("旅/ 月.jpg "));
    }

    @Test public void malformedBatchesRejectedBeforePrompt() throws Exception {
        JSONObject raw = offer();
        JSONObject files = raw.getJSONObject("files");
        for (Object bad : new Object[]{-1, 0.5, "5", JSONObject.NULL, true, Long.MAX_VALUE}) {
            files.getJSONObject("a").put("size", bad);
            assertThrows(IllegalArgumentException.class, () -> new Batch(raw, "sender"));
        }
        files.put("a", file("wrong", 0));
        assertThrows(IllegalArgumentException.class, () -> new Batch(raw, "sender"));
        files.put("a", file("a", 0).put("sha256", "malformed"));
        assertThrows(IllegalArgumentException.class, () -> new Batch(raw, "sender"));
        raw.put("files", new JSONObject());
        assertThrows(IllegalArgumentException.class, () -> new Batch(raw, "sender"));
        for (int i=0; i<101; i++) raw.getJSONObject("files").put("f"+i, file("f"+i, 0));
        assertThrows(IllegalArgumentException.class, () -> new Batch(raw, "sender"));
    }

    @Test public void spaceReserveCannotOverflow() {
        assertTrue(fits(1, RESERVE + 1));
        assertFalse(fits(2, RESERVE + 1));
        assertFalse(fits(-1, Long.MAX_VALUE));
        assertFalse(fits(Long.MAX_VALUE, Long.MAX_VALUE));
        assertFalse(fits(0, RESERVE - 1));
    }

    @Test public void explicitApprovalRequiredAndDeclineFinal() throws Exception {
        Batch b = new Batch(offer(), "sender");
        assertNull(b.response());
        b.decide(false);
        b.decide(true);
        assertNull(b.response());
        assertEquals(0, b.decision.getCount());
    }

    @Test public void ticketBoundToPeerSessionAndFileAndSingleUse() throws Exception {
        Batch b = new Batch(offer(), "sender");
        b.decide(true);
        JSONObject reply = b.response();
        String session = reply.getString("sessionId");
        String ticket = reply.getJSONObject("files").getString("a");
        assertNull(b.claim("different", session, "a", ticket));
        assertNull(b.claim("sender", "invalid", "a", ticket));
        assertNull(b.claim("sender", session, "b", ticket));
        assertNull(b.claim("sender", session, "a", null));
        assertNull(b.claim("sender", session, "a", "invalid"));
        assertSame(b.items.get("a"), b.claim("sender", session, "a", ticket));
        assertNull(b.claim("sender", session, "a", ticket));
        b.cancel();
        assertFalse(b.matches("sender", session));
        assertNull(b.response());
    }

    @Test public void cancelRemovesPartialsAndReleasesApprovalWait() throws Exception {
        Batch b = new Batch(offer(), "sender");
        File dir = storage.newFolder();
        File f = b.begin(dir), g = b.begin(dir);
        b.cancel();
        b.cancel();
        assertFalse(f.exists());
        assertFalse(g.exists());
        assertEquals(0, b.decision.getCount());
        assertThrows(IOException.class, () -> b.open(f));
        assertThrows(IOException.class, () -> b.begin(dir));
        assertThrows(IOException.class, () -> b.commit(f, b.items.get("a")));
    }

    @Test public void truncatedFileNeverCommittedAndCollisionsNeverOverwrite() throws Exception {
        Batch b = new Batch(offer(), "sender");
        b.decide(true);
        File dir = storage.newFolder();
        File a = b.begin(dir), c = b.begin(dir);
        assertThrows(IOException.class, () -> b.commit(a, b.items.get("a")));
        Files.write(a.toPath(), new byte[]{1, 2, 3});
        Files.write(c.toPath(), new byte[]{4});
        assertFalse(b.commit(a, b.items.get("a")));
        assertTrue(b.commit(c, b.items.get("b")));
        b.cancel();
        assertNotEquals(b.items.get("a").saved, b.items.get("b").saved);
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(b.items.get("a").saved.toPath()));
    }

    @Test public void idleAndGraceWindowsAreBounded() {
        ReceiveWindow window = new ReceiveWindow(0);
        assertFalse(window.expired(299999));
        assertTrue(window.expired(300000));
        window = new ReceiveWindow(1);
        window.activity(200000);
        assertFalse(window.expired(499999));
        window.complete(400000);
        window.activity(402999);
        assertTrue(window.expired(403000));
        window = new ReceiveWindow(0);
        window.close();
        window.activity(1);
        assertTrue(window.expired(1));
    }

    private LocalSendHttp http(String headers, String body) throws IOException {
        String wire = "POST " + BASE + "upload?fileId=a%2Bb HTTP/1.1\r\n" + headers + "\r\n\r\n" + body;
        return new LocalSendHttp(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)),
                new ByteArrayOutputStream());
    }

    @Test public void streamsChunkedUploads() throws Exception {
        LocalSendHttp r = http("Transfer-Encoding: chunked", "3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n");
        assertEquals("a+b", r.query.get("fileId"));
        byte[] buf = new byte[2];
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        for (int n; (n=r.read(buf))>=0;) result.write(buf, 0, n);
        assertEquals("abcde", result.toString("UTF-8"));
    }

    @Test public void rejectsAmbiguousOrTruncatedHttpBodies() throws Exception {
        assertThrows(IOException.class, () -> http("Content-Length: 5\r\nTransfer-Encoding: chunked",""));
        assertThrows(IOException.class, () -> http("Content-Length: 1\r\nContent-Length: 2",""));
        assertThrows(IOException.class, () -> http("Content-Length: 1000000","").json());
        assertThrows(IOException.class, () -> http("Content-Length: 4","{}").json());
        assertThrows(IOException.class, () -> http("Transfer-Encoding: chunked","2\r\na").json());
        assertThrows(IOException.class, () -> LocalSendHttp.parseObject("[".repeat(100)));
        assertEquals(4L, new Batch(LocalSendHttp.parseObject(offer().toString()), "peer").total);
    }

    @Test public void enforcesFileAndBatchCapsFreezesDestinationAndTracksPerItemOutcomes() throws Exception {
        JSONObject tooBig = offer();
        tooBig.getJSONObject("files").getJSONObject("a").put("size", MAX_FILE_BYTES + 1L);
        assertThrows(IllegalArgumentException.class, () -> new Batch(tooBig, "sender"));

        JSONObject overBatch = new JSONObject()
                .put("info", new JSONObject().put("alias", "Laptop"))
                .put("files", new JSONObject()
                        .put("f1", file("f1", MAX_FILE_BYTES))
                        .put("f2", file("f2", MAX_FILE_BYTES))
                        .put("f3", file("f3", 1L)));
        assertThrows(IllegalArgumentException.class, () -> new Batch(overBatch, "sender"));

        assertThrows(IllegalArgumentException.class, () -> filename("foo%2fbar.jpg"));
        assertThrows(IllegalArgumentException.class, () -> filename("foo%5cbar.jpg"));
        assertThrows(IllegalArgumentException.class, () -> filename("foo%2ebar.jpg"));
        assertThrows(IllegalArgumentException.class, () -> filename("foo%00bar.jpg"));
        assertThrows(IllegalArgumentException.class, () -> filename("trail."));

        Batch b = new Batch(offer(), "sender");
        b.decide(true, "download");
        b.decide(true, "pictures"); // ignored once frozen
        assertEquals("download", b.destination());
        assertFalse(b.finishItem(b.items.get("a"), LocalSendSave.SaveOutcome.SHARED));
        assertFalse(b.finishItem(b.items.get("a"), LocalSendSave.SaveOutcome.PRIVATE_FALLBACK)); // duplicate ignored
        assertTrue(b.finishItem(b.items.get("b"), LocalSendSave.SaveOutcome.PRIVATE_FALLBACK));
        assertEquals(LocalSendSave.SaveOutcome.SHARED, b.items.get("a").outcome);
        assertEquals(LocalSendSave.SaveOutcome.PRIVATE_FALLBACK, b.items.get("b").outcome);
    }
}
