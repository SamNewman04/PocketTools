package com.samnewman04.hero16;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Carries on recording after a restart or an app update, if it was on before. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Store.get(context).isOn()) RecorderService.send(context, RecorderService.ACTION_START);
    }
}
