package com.mahmud.quickdrop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        try { QDService.start(c); } catch (Exception ignored) {}
    }
}
