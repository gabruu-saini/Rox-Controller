package com.rox.controller.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Restarts the phone control server on boot or launcher update without bringing Home to the front. */
public class PhoneStarter extends BroadcastReceiver {
    private static final String TAG = "PhoneStarter";

    @Override
    public void onReceive(Context c, Intent i) {
        if (c == null) return;
        try {
            c.startForegroundService(new Intent(c, PhoneService.class));
        } catch (Throwable t) {
            // Android 12-16 background/boot restrictions must never crash the launcher receiver.
            Log.w(TAG, "Deferred PhoneService start: " + t.getClass().getSimpleName());
        }
    }
}
