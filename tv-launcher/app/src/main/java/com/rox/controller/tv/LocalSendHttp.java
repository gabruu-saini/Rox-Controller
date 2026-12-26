package com.rox.controller.tv;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** One bounded HTTP/1.x request per connection. Never buffer an uploaded file in memory. */
final class LocalSendHttp {
    static final int META_LIMIT = 256 * 1024;
    final String method, path;
    final Map<String,String> query = new HashMap<>();
    final long length;
    private final boolean chunked;
    private final InputStream in;
    private int remainingHeaders = 16 * 1024;
    private long left;
    private boolean lastChunk;

    LocalSendHttp(InputStream in, OutputStream out) throws IOException {
        this.in = in;
        String[] request = line().split(" ");
        if (request.length != 3 || !request[2].startsWith("HTTP/1.")) throw new IOException();
        method = request[0];
        String[] url = request[1].split("\\?", 2);
        path = url[0];
        if (url.length > 1) {
            for (String part : url[1].split("&")) {
                int pos = part.indexOf('=');
                if (pos < 1) continue;
                String key = URLDecoder.decode(part.substring(0, pos), "UTF-8");
                if (query.put(key, URLDecoder.decode(part.substring(pos + 1), "UTF-8")) != null) throw new IOException();
            }
        }
        boolean chunks = false, expect = false;
        long size = -1;
        for (;;) {
            String line = line();
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon < 1) throw new IOException();
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("content-length".equals(name)) {
                if (size != -1 || !value.matches("[0-9]{1,19}")) throw new IOException();
                size = Long.parseLong(value);
            } else if ("transfer-encoding".equals(name)) {
                if (chunks || !"chunked".equalsIgnoreCase(value)) throw new IOException();
                chunks = true;
            } else if ("expect".equals(name)) {
                expect = "100-continue".equalsIgnoreCase(value);
            }
        }
        if (chunks && size != -1) throw new IOException();
        chunked = chunks;
        length = chunks ? -1 : Math.max(0, size);
        left = Math.max(0, length);
        if (expect) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    private String line() throws IOException {
        StringBuilder result = new StringBuilder();
        while (--remainingHeaders >= 0) {
            int ch = in.read();
            if (ch == '\r' && in.read() == '\n') return result.toString();
            if (ch < 0 || ch == '\n' || result.length() >= 4096) throw new IOException();
            result.append((char)ch);
        }
        throw new IOException();
    }

    int read(byte[] buffer) throws IOException {
        if (left == 0 && chunked && !lastChunk) {
            remainingHeaders = 512;
            String hex = line().split(";", 2)[0];
            if (!hex.matches("[0-9a-fA-F]{1,15}")) throw new IOException();
            left = Long.parseLong(hex, 16);
            lastChunk = left == 0;
            if (lastChunk && !line().isEmpty()) throw new IOException();
        }
        if (left == 0) return -1;
        int n = in.read(buffer, 0, (int)Math.min(left, buffer.length));
        if (n <= 0) throw new IOException();
        left -= n;
        if (chunked && left == 0 && !line().isEmpty()) throw new IOException();
        return n;
    }

    JSONObject json() throws IOException, JSONException {
        if (length > META_LIMIT) throw new IOException();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = read(buf)) >= 0;) {
            if (bytes.size() + n > META_LIMIT) throw new IOException();
            bytes.write(buf, 0, n);
        }
        return parseObject(bytes.toString("UTF-8"));
    }

    static JSONObject parseObject(String text) throws IOException, JSONException {
        // Limit nesting before handing untrusted metadata to the recursive Android parser.
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted && c == '\\') { i++; continue; }
            if (c == '"') quoted = !quoted;
            if (!quoted) {
                if (c == '{' || c == '[') depth++;
                if (c == '}' || c == ']') depth--;
                if (depth < 0 || depth > 16) throw new IOException();
                if (c == '\'' || c == '/' || c == '#') throw new IOException();
            }
        }
        if (quoted || depth != 0) throw new IOException();
        return new JSONObject(text);
    }

    static void send(OutputStream out, int status, JSONObject json) throws IOException {
        byte[] body = json == null ? new byte[0] : json.toString().getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Error")
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
