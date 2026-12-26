package com.rox.controller.tv;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static com.rox.controller.tv.LocalSendProtocol.*;

/** Discovery is optional on networks that filter multicast. Register and info stay available. */
final class LocalSendDiscovery implements AutoCloseable {
    private final MulticastSocket socket;
    private final InetAddress group;
    private final WifiManager.MulticastLock lock;
    private final byte[] initial, reply;
    private final String fingerprint;

    LocalSendDiscovery(Context ctx, String alias, String fingerprint) throws Exception {
        this.fingerprint = fingerprint;
        initial = announcement(alias, fingerprint, true).toString().getBytes(StandardCharsets.UTF_8);
        reply = announcement(alias, fingerprint, false).toString().getBytes(StandardCharsets.UTF_8);
        group = InetAddress.getByName(GROUP);
        WifiManager wifi = ctx.getApplicationContext().getSystemService(WifiManager.class);
        lock = wifi == null ? null : wifi.createMulticastLock("Rox LocalSend");
        socket = new MulticastSocket(null);
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT));
            socket.setTimeToLive(1);
            if (lock != null) lock.acquire();
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    void run() {
        try {
            java.util.List<NetworkInterface> interfaces = new java.util.ArrayList<>();
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || !nic.supportsMulticast()) continue;
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (!(address instanceof Inet4Address)) continue;
                    try {
                        socket.joinGroup(new InetSocketAddress(group, PORT), nic);
                        interfaces.add(nic);
                    } catch (java.io.IOException ignored) {}
                    break;
                }
            }
            if (interfaces.isEmpty()) socket.joinGroup(group);
            announce(initial, interfaces);
            byte[] data = new byte[4096];
            DatagramPacket packet = new DatagramPacket(data, data.length);
            long last = 0;
            while (!socket.isClosed()) {
                packet.setLength(data.length);
                socket.receive(packet);
                long now = SystemClock.elapsedRealtime();
                if (now - last < 450) continue;
                try {
                    String text = new String(data, 0, packet.getLength(), StandardCharsets.UTF_8);
                    if (wantsReply(LocalSendHttp.parseObject(text), fingerprint)) {
                        last = now;
                        announce(reply, interfaces);
                    }
                } catch (Exception malformed) { /* Ignore unrelated datagrams. */ }
            }
        } catch (Exception unavailable) {
            if (!socket.isClosed()) android.util.Log.i("RoxReceive", "Multicast unavailable; using HTTP discovery");
        } finally {
            close();
        }
    }

    private void announce(byte[] data, java.util.List<NetworkInterface> interfaces) throws java.io.IOException {
        DatagramPacket packet = new DatagramPacket(data, data.length, group, PORT);
        if (interfaces.isEmpty()) socket.send(packet);
        for (NetworkInterface nic : interfaces) {
            try {
                socket.setNetworkInterface(nic);
                socket.send(packet);
            } catch (java.io.IOException ignored) {}
        }
    }

    @Override public synchronized void close() {
        socket.close();
        if (lock != null && lock.isHeld()) lock.release();
    }
}
