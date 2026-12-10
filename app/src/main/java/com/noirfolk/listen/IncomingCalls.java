package com.noirfolk.listen;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.telephony.TelephonyManager;

import java.util.UUID;

public final class IncomingCalls extends BroadcastReceiver {
    static final String RECORD = "listen.RECORD_CALL";
    static final String SESSION = "incoming_session";
    static final String CHANNEL = "incoming_calls";
    private static final String CONNECTED = "incoming_connected";
    private static final int PROMPT_ID = 2;
    static Runnable onCallEnded;

    static void createChannel(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        var channel = new NotificationChannel(CHANNEL, "Incoming call prompts",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setSound(null, null);
        manager.createNotificationChannel(channel);
    }

    static boolean permissionGranted(Context context) {
        return context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean promptsAvailable(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled() && channel != null
                && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    @SuppressWarnings("deprecation")
    static boolean isActive(Context context, String session) {
        SharedPreferences prefs = RecordingService.preferences(context);
        if (session == null || !session.equals(prefs.getString(SESSION, null))
                || !prefs.getBoolean(CONNECTED, false) || !permissionGranted(context)) return false;
        var telephony = context.getSystemService(TelephonyManager.class);
        try {
            return telephony != null && telephony.getCallState() == TelephonyManager.CALL_STATE_OFFHOOK;
        } catch (SecurityException revoked) {
            return false;
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction()) || !permissionGranted(context)) {
            return;
        }
        String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        SharedPreferences prefs = RecordingService.preferences(context);
        String session = prefs.getString(SESSION, null);
        boolean connected = prefs.getBoolean(CONNECTED, false);
        if (TelephonyManager.EXTRA_STATE_RINGING.equals(state) && session == null) {
            prefs.edit().putString(SESSION, UUID.randomUUID().toString()).apply();
        } else if (TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state) && session != null && !connected) {
            prefs.edit().putBoolean(CONNECTED, true).apply();
            if (!RecordingService.state.recording()) showPrompt(context, session);
        } else if (TelephonyManager.EXTRA_STATE_IDLE.equals(state) && session != null) {
            prefs.edit().remove(SESSION).remove(CONNECTED).apply();
            dismiss(context);
            if (connected && onCallEnded != null) onCallEnded.run();
        }
    }

    private static void showPrompt(Context context, String session) {
        createChannel(context);
        if (!promptsAvailable(context) || !RecordingService.controlsAvailable(context)
                || !RecordingService.microphoneAvailable(context)) return;
        Intent open = new Intent(context, MainActivity.class).setAction(RECORD)
                .setData(Uri.parse("listen://incoming/" + session))
                .putExtra(SESSION, session)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent record = PendingIntent.getActivity(context, PROMPT_ID, open, PendingIntent.FLAG_IMMUTABLE);
        Notification prompt = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_record_status)
                .setContentTitle("Incoming call")
                .setContentText("Tap to record this call with the microphone")
                .setContentIntent(record)
                .addAction(new Notification.Action.Builder(null, "Record call", record).build())
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build();
        context.getSystemService(NotificationManager.class).notify(PROMPT_ID, prompt);
    }

    static void dismiss(Context context) {
        context.getSystemService(NotificationManager.class).cancel(PROMPT_ID);
    }
}
