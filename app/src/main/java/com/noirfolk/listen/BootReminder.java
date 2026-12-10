package com.noirfolk.listen;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReminder extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || !RecordingService.preferences(context).getBoolean("remind_after_restart", false)) return;

        RecordingService.createChannels(context);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        manager.notify(RecordingService.REMINDER_ID, new Notification.Builder(context, RecordingService.RESULTS)
                .setSmallIcon(R.drawable.ic_record_status)
                .setContentTitle("Turn on automatic recording")
                .setContentText("Open Listen to turn it back on after this restart.")
                .setContentIntent(RecordingService.openApp(context))
                .setAutoCancel(true)
                .build());
    }
}
