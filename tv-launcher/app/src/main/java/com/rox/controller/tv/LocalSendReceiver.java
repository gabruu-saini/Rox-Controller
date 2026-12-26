package com.rox.controller.tv;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.rox.controller.tv.LocalSendProtocol.*;

/** Created for one visible receive window only. No daemon, alarm or persistent service. */
final class LocalSendReceiver implements AutoCloseable {
    interface Listener {
        void waiting(String alias);
        void offer(Batch batch);
        void progress(long received, long total);
        void finished(Batch batch);
        void stopped(String reason);
    }

    private final Context app;
    private final Listener listener;
    private final String alias;
    private final String fingerprint;
    private final ReceiveWindow window = new ReceiveWindow(now());
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong lastUpdate = new AtomicLong();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ThreadPoolExecutor clients = new ThreadPoolExecutor(0, 8, 15,
            TimeUnit.SECONDS, new SynchronousQueue<>());
    private volatile boolean closed;
    private volatile Batch batch;
    private File directory;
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

    private void listen() {
        try {
            File downloads = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (downloads == null) throw new IOException();
            directory = new File(downloads, "Rox");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException();
            File[] abandoned = directory.listFiles((d,n) -> n.startsWith(".rox-") && n.endsWith(".part"));
            if (abandoned != null) for (File f : abandoned) f.delete();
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
        return Math.min(new StatFs(directory.getAbsolutePath()).getAvailableBytes(),
                new StatFs(Environment.getDataDirectory().getAbsolutePath()).getAvailableBytes());
    }

    private void receive(LocalSendHttp r, Batch current, Item item, OutputStream out) throws IOException {
        int status = 400;
        boolean done = false;
        try {
            if (r.length >= 0 && r.length != item.size) throw new IOException();
            if (!fits(item.size, free())) { status = 507; throw new IOException(); }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            File temp = current.begin(directory);
            long received = 0, checkAt = 0;
            try (FileOutputStream file = current.open(temp)) {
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
                file.getFD().sync();
            }
            if (!item.digest.isEmpty() && !hex(digest.digest()).equalsIgnoreCase(item.digest)) {
                status = 422;
                throw new IOException();
            }
            done = current.commit(temp, item);
            status = 200;
        } catch (Exception failed) {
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
        clients.shutdownNow();
        timer.shutdownNow();
        if (reason != null) listener.stopped(reason);
    }

    @Override public void close() { stop(null); }
}
