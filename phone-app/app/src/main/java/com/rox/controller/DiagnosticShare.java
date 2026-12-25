package com.rox.controller;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;

/** Build attachments only after confirmation. No network or persistent URI grants. */
final class DiagnosticShare {
    private DiagnosticShare() {}

    static void copy(Activity activity, String title, String text) {
        try {
            activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(title, text));
            Toast.makeText(activity, "Copied to clipboard", Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Toast.makeText(activity, "Could not copy", Toast.LENGTH_SHORT).show();
        }
    }

    static void choose(Activity activity, Intent send, String title) {
        Intent chooser = Intent.createChooser(send, title);
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[]{activity.getComponentName()});
        try {
            activity.startActivity(chooser);
        } catch (RuntimeException e) {
            Toast.makeText(activity, "Sharing unavailable", Toast.LENGTH_SHORT).show();
        }
    }

    static Intent report(File cache, String log, Bitmap image) throws IOException {
        String base = "report-" + UUID.randomUUID().toString().replace("-", "");
        File text = ReportFiles.create(cache, base + ".txt");
        File png = null;
        try {
            try (FileOutputStream out = new FileOutputStream(text)) {
                out.write(log.getBytes(StandardCharsets.UTF_8));
            }
            Uri logUri = BugReportProvider.uriFor(text);
            ClipData clips = ClipData.newRawUri("Rox report", logUri);
            Intent send;
            if (image == null) {
                send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, logUri);
            } else {
                png = ReportFiles.create(cache, base + ".png");
                try (FileOutputStream out = new FileOutputStream(png)) {
                    if (!image.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("Screenshot failed");
                }
                Uri imageUri = BugReportProvider.uriFor(png);
                clips.addItem(new ClipData.Item(imageUri));
                ArrayList<Uri> streams = new ArrayList<>();
                streams.add(logUri);
                streams.add(imageUri);
                send = new Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams);
            }
            send.setClipData(clips);
            return send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (IOException | RuntimeException e) {
            text.delete();
            if (png != null) png.delete();
            throw e;
        }
    }
}
