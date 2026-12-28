package com.rox.controller.tv;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.rox.controller.tv.LocalSendProtocol.*;

/**
 * Created for one visible receive window only. No daemon, alarm, or persistent service.
 * Stores verified files in app-private {@code filesDir/Rox/received} first, then optionally
 * streams approved items to {@code tvd} for public Download/Pictures/USB destinations.
 */
final class LocalSendReceiver implements AutoCloseable {
    interface Listener {
        void waiting(String alias);
        void offer(Batch batch);
        void progress(long received, long total);
        default void saving(long done, long total, String destinationLabel) {}
        void finished(Batch batch);
        void stopped(String reason);
    }

    private final Context app;
    private final Listener listener;
    private final String alias;
    private final String fingerprint;
    private final String sessionDirName = UUID.randomUUID().toString();
    private final ReceiveWindow window = new ReceiveWindow(now());
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong exportDone = new AtomicLong();
    private final AtomicLong lastUpdate = new AtomicLong();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Set<Socket> exportSockets = ConcurrentHashMap.newKeySet();
    private final Semaphore exportGate = new Semaphore(1);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ThreadPoolExecutor clients = new ThreadPoolExecutor(0, 8, 15,
            TimeUnit.SECONDS, new SynchronousQueue<>());
    private volatile boolean closed;
    private volatile Batch batch;
    private File receivedDir;
    private File stagingRoot;
    private File sessionDir;
    private ServerSocket server;
    private LocalSendDiscovery discovery;

    LocalSendReceiver(Context context, String alias, Listener listener) {
        app = context.getApplicationContext();
        this.listener = listener;
        this.alias = alias;
        android.content.SharedPreferences prefs = app.getSharedPreferences("localsend", Context.MODE_PRIVATE);
        String id = prefs.getString("fingerprint", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString("fingerprint", id).apply();
        }
        fingerprint = id;
    }

    private static long now() { return SystemClock.elapsedRealtime(); }

    void start() {
        new Thread(this::listen, "Rox receive").start();
    }

    List<String> storageChoices() {
        return LocalSendSave.choices(TvdClient.shared());
    }

    private void listen() {
        try {
            File base = app.getFilesDir();
            if (base == null) throw new IOException();
            File roxRoot = ensurePrivateDir(base, "Rox");
            receivedDir = ensurePrivateDir(roxRoot, "received");
            stagingRoot = ensurePrivateDir(roxRoot, "staging");
            reclaimAbandonedStaging(stagingRoot);
            sessionDir = ensurePrivateDir(stagingRoot, sessionDirName);

            synchronized (this) {
                if (closed) return;
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(PORT), 8);
                try {
                    discovery = new LocalSendDiscovery(app, alias, fingerprint);
                    new Thread(discovery::run, "Rox discovery").start();
                } catch (Exception unsupported) {
                    android.util.Log.i("RoxReceive", "UDP unavailable; using HTTP discovery");
                }
                timer.scheduleAtFixedRate(() -> {
                    if (window.expired(now())) stop(window.complete() ? null : "Receive mode timed out");
                }, 1, 1, TimeUnit.SECONDS);
                listener.waiting(alias);
            }
            while (!closed) {
                Socket socket = server.accept();
                synchronized (this) {
                    if (closed) { socket.close(); break; }
                    sockets.add(socket);
                    try {
                        clients.execute(() -> handle(socket));
                    } catch (java.util.concurrent.RejectedExecutionException busy) {
                        sockets.remove(socket);
                        socket.close();
                    }
                }
            }
        } catch (Exception e) {
            if (!closed) stop("Could not open receiver. Check storage and port 53317");
        }
    }

    private static File ensurePrivateDir(File parent, String child) throws Exception {
        String parentCanon = parent.getCanonicalPath();
        File target = new File(parent, child);
        if (target.exists() || isSymlink(target)) {
            StructStat st = Os.lstat(target.getAbsolutePath());
            if (!OsConstants.S_ISDIR(st.st_mode) || OsConstants.S_ISLNK(st.st_mode)) {
                throw new IOException("unsafe dir");
            }
        } else if (!target.mkdir()) {
            throw new IOException("mkdir failed");
        }
        String targetCanon = target.getCanonicalPath();
        if (!targetCanon.equals(parentCanon + File.separator + child)) {
            throw new IOException("canonical mismatch");
        }
        return target;
    }

    private static boolean isSymlink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getAbsolutePath()).st_mode);
        } catch (Exception ignored) {
            return false;
        }
    }

    private void reclaimAbandonedStaging(File root) {
        File[] children = root.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.getName().equals(sessionDirName)) continue;
            if (child.getName().startsWith("preview-")) continue;
            if (isSymlink(child)) continue;
            deleteQuietly(child);
        }
    }

    private static void deleteQuietly(File f) {
        if (f == null || isSymlink(f)) return;
        if (f.isDirectory()) {
            File[] list = f.listFiles();
            if (list != null) for (File c : list) deleteQuietly(c);
        }
        f.delete();
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(30_000);
            OutputStream out = client.getOutputStream();
            try {
                LocalSendHttp request = new LocalSendHttp(new BufferedInputStream(client.getInputStream()), out);
                route(request, client.getInetAddress().getHostAddress(), out);
            } catch (JSONException | IllegalArgumentException | IOException invalid) {
                LocalSendHttp.send(out, 400, null);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        } catch (IOException ignored) {
            // Closing the window interrupts pending socket reads.
        } finally {
            sockets.remove(socket);
        }
    }

    private void route(LocalSendHttp r, String peer, OutputStream out)
            throws IOException, JSONException, InterruptedException {
        if (r.path.equals(BASE + "info") && r.method.equals("GET")) {
            LocalSendHttp.send(out, 200, info(alias, fingerprint));
            return;
        }
        if (!r.method.equals("POST")) { LocalSendHttp.send(out, 405, null); return; }
        switch (r.path) {
            case BASE + "register":
                r.json();
                LocalSendHttp.send(out, 200, info(alias, fingerprint));
                return;
            case BASE + "prepare-upload":
                prepare(new Batch(r.json(), peer), out);
                return;
            case BASE + "cancel":
                Batch pending = batch;
                if (pending != null && pending.matches(peer, r.query.get("sessionId"))) {
                    try { LocalSendHttp.send(out, 200, null); }
                    finally { stop("Transfer cancelled by sender"); }
                } else LocalSendHttp.send(out, 403, null);
                return;
            case BASE + "upload":
                Batch current = batch;
                Item item = current == null ? null : current.claim(peer, r.query.get("sessionId"),
                        r.query.get("fileId"), r.query.get("token"));
                if (item == null) { LocalSendHttp.send(out, 403, null); return; }
                receive(r, current, item, out);
                return;
            default:
                LocalSendHttp.send(out, 404, null);
        }
    }

    private void prepare(Batch offer, OutputStream out) throws IOException, JSONException, InterruptedException {
        if (!fits(offer.total, free())) { LocalSendHttp.send(out, 507, null); return; }
        synchronized (this) {
            if (closed || batch != null) { LocalSendHttp.send(out, 409, null); return; }
            batch = offer;
            window.activity(now());
            listener.offer(offer);
        }
        offer.decision.await(90, TimeUnit.SECONDS);
        JSONObject reply = offer.response();
        if (reply == null) {
            try { LocalSendHttp.send(out, 403, null); }
            finally { stop("Request declined"); }
        } else {
            window.activity(now());
            try { LocalSendHttp.send(out, 200, reply); }
            catch (IOException disconnected) { stop("Sender disconnected"); }
        }
    }

    private long free() {
        return Math.min(new StatFs(receivedDir.getAbsolutePath()).getAvailableBytes(),
                new StatFs(Environment.getDataDirectory().getAbsolutePath()).getAvailableBytes());
    }

    private File createExclusivePartial(Batch current) throws Exception {
        for (int attempt = 0; attempt < 8; attempt++) {
            File candidate = new File(sessionDir, ".rox-" + UUID.randomUUID() + ".part");
            try {
                FileDescriptor fd = Os.open(
                        candidate.getAbsolutePath(),
                        OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL
                                | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                        0600);
                Os.close(fd);
                current.trackPartial(candidate);
                return candidate;
            } catch (android.system.ErrnoException e) {
                if (e.errno != OsConstants.EEXIST) throw new IOException("create partial failed");
            }
        }
        throw new IOException("partial collision");
    }

    private File commitExclusiveToReceived(File temp, Item item) throws Exception {
        for (int n = 0; n <= 999; n++) {
            String candidateName = n == 0 ? item.name : (n + "-" + item.name);
            File dest = new File(receivedDir, candidateName);
            try {
                Os.link(temp.getAbsolutePath(), dest.getAbsolutePath());
                temp.delete();
                return dest;
            } catch (android.system.ErrnoException e) {
                if (e.errno == OsConstants.EEXIST) continue;
                // Fallback for filesystems without hard links: exclusive create + copy + sync.
                if (e.errno == OsConstants.EXDEV || e.errno == OsConstants.EPERM) {
                    return copyExclusiveAndSync(temp, candidateName);
                }
                throw new IOException("link failed");
            }
        }
        throw new IOException("suffix exhausted");
    }

    private File copyExclusiveAndSync(File src, String baseName) throws Exception {
        for (int n = 0; n <= 999; n++) {
            String candidateName = n == 0 ? baseName : (n + "-" + baseName);
            File dest = new File(receivedDir, candidateName);
            FileDescriptor fd;
            try {
                fd = Os.open(
                        dest.getAbsolutePath(),
                        OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL
                                | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                        0600);
            } catch (android.system.ErrnoException e) {
                if (e.errno == OsConstants.EEXIST) continue;
                throw new IOException("dest open failed");
            }
            try (FileInputStream in = new FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(fd)) {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                out.flush();
                out.getFD().sync();
            } catch (Exception ex) {
                dest.delete();
                throw ex;
            } finally {
                try { Os.close(fd); } catch (Exception ignored) {}
            }
            src.delete();
            return dest;
        }
        throw new IOException("suffix exhausted");
    }

    private boolean isFirstOfferImage(Batch current, Item target) {
        for (Item it : current.items.values()) {
            if (it.image()) return it == target;
        }
        return false;
    }

    private void receive(LocalSendHttp r, Batch current, Item item, OutputStream out) throws IOException {
        int status = 400;
        boolean done = false;
        File temp = null;
        try {
            if (r.length >= 0 && r.length != item.size) throw new IOException();
            if (!fits(item.size, free())) { status = 507; throw new IOException(); }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            temp = createExclusivePartial(current);
            long received = 0, checkAt = 0;
            FileDescriptor fd = Os.open(temp.getAbsolutePath(),
                    OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0600);
            try (FileOutputStream file = new FileOutputStream(fd)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = r.read(buf)) >= 0;) {
                    if (closed || n > item.size - received) throw new IOException();
                    if (received >= checkAt) {
                        if (!fits(item.size - received, free())) { status = 507; throw new IOException(); }
                        checkAt = received + 1024 * 1024;
                    }
                    file.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    received += n;
                    bytes.addAndGet(n);
                    long time = now(), last = lastUpdate.get();
                    window.activity(time);
                    if (time - last >= 150 && lastUpdate.compareAndSet(last, time)) {
                        listener.progress(bytes.get(), current.total);
                    }
                }
                if (received != item.size) throw new IOException();
                file.flush();
                file.getFD().sync();
            }
            if (!item.digest.isEmpty() && !hex(digest.digest()).equalsIgnoreCase(item.digest)) {
                status = 422;
                throw new IOException();
            }
            File committed = commitExclusiveToReceived(temp, item);
            current.removePartial(temp);
            temp = null;
            item.saved = committed;

            // Optional export to public Download/Pictures/USB via UID 2000 tvd loopback stream.
            String chosenDest = current.destination();
            LocalSendSave.SaveOutcome outcome = LocalSendSave.SaveOutcome.PRIVATE;
            if (!LocalSendSave.PRIVATE.equals(chosenDest) && !closed) {
                window.activity(now());
                listener.saving(exportDone.get(), current.total, LocalSendSave.displayLabel(chosenDest));
                outcome = exportWithPermit(item, committed, chosenDest);
                exportDone.addAndGet(item.size);
                window.activity(now());
                listener.saving(exportDone.get(), current.total, LocalSendSave.displayLabel(chosenDest));
                if (outcome == LocalSendSave.SaveOutcome.SHARED) {
                    if (isFirstOfferImage(current, item)) {
                        // Move preview copy into dedicated staging subdir so 3 s listener close won't remove it.
                        File previewDir = ensurePrivateDir(stagingRoot, "preview-" + sessionDirName);
                        File moved = new File(previewDir, committed.getName());
                        if (committed.renameTo(moved)) {
                            item.saved = moved;
                        }
                    } else {
                        if (!committed.delete()) {
                            item.displayName = item.displayName + " (also in App storage)";
                        } else {
                            item.saved = null;
                        }
                    }
                }
            }
            done = current.finishItem(item, outcome);
            status = 200;
        } catch (Exception failed) {
            if (temp != null) {
                current.removePartial(temp);
                temp.delete();
            }
            try { LocalSendHttp.send(out, status, null); }
            finally { stop(status == 507 ? "Not enough free space" : "Transfer failed"); }
            return;
        }
        try {
            LocalSendHttp.send(out, status, null);
        } finally {
            if (done && !closed) {
                window.complete(now());
                listener.finished(current);
            }
        }
    }

    private LocalSendSave.SaveOutcome exportWithPermit(Item item, File committed, String destId) {
        if (closed) return LocalSendSave.SaveOutcome.PRIVATE_FALLBACK;
        boolean acquired = false;
        try {
            acquired = exportGate.tryAcquire(2, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return LocalSendSave.SaveOutcome.PRIVATE_FALLBACK;
        }
        if (!acquired) return LocalSendSave.SaveOutcome.PRIVATE_FALLBACK;
        try {
            TvdClient client = TvdClient.shared();
            if (client == null || !client.isHybridActive()) {
                return LocalSendSave.SaveOutcome.PRIVATE_FALLBACK;
            }
            return LocalSendSave.deliver(item, committed, destId,
                    (id, name, len, in) -> client.saveStorage(id, name, len, in, sock -> {
                        if (sock != null) exportSockets.add(sock);
                    }));
        } finally {
            exportSockets.clear();
            exportGate.release();
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    private synchronized void stop(String reason) {
        if (closed) return;
        closed = true;
        window.close();
        if (batch != null) {
            batch.cancel();
            batch = null;
        }
        if (discovery != null) discovery.close();
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        for (Socket socket : sockets) try { socket.close(); } catch (IOException ignored) {}
        for (Socket socket : exportSockets) try { socket.close(); } catch (IOException ignored) {}
        exportSockets.clear();
        if (sessionDir != null) deleteQuietly(sessionDir);
        clients.shutdownNow();
        timer.shutdownNow();
        if (reason != null) listener.stopped(reason);
    }

    @Override public void close() { stop(null); }
}
