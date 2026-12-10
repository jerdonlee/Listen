package com.noirfolk.listen;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Person;
import android.content.ComponentName;
import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.telecom.TelecomManager;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public final class CallNames extends NotificationListenerService {
    record Label(String app, String caller) { }
    private record ActiveCall(Label label, boolean phone, long posted) { }

    static final String UNKNOWN = "Unknown caller";
    private static final Map<String, ActiveCall> calls = new HashMap<>();
    private static final Map<String, String> apps = Map.of(
            "com.whatsapp", "WhatsApp",
            "com.whatsapp.w4b", "WhatsApp Business",
            "com.facebook.orca", "Messenger",
            "com.viber.voip", "Viber",
            "com.google.android.apps.tachyon", "Google Meet",
            "org.telegram.messenger", "Telegram",
            "org.thoughtcrime.securesms", "Signal");

    static boolean enabled(Context context) {
        return context.getSystemService(NotificationManager.class)
                .isNotificationListenerAccessGranted(new ComponentName(context, CallNames.class));
    }

    static boolean isCall(int mode) {
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
    }

    static Label current(Context context, int mode) {
        boolean phone = mode == AudioManager.MODE_IN_CALL;
        if (isCall(mode) && enabled(context)) {
            ActiveCall latest = calls.values().stream().filter(call -> call.phone == phone)
                    .max(Comparator.comparingLong(ActiveCall::posted)).orElse(null);
            if (latest != null) return latest.label;
        }
        return new Label(phone ? "Phone" : isCall(mode) ? "Internet call" : "Microphone", UNKNOWN);
    }

    @Override public void onListenerConnected() {
        calls.clear();
        StatusBarNotification[] active = getActiveNotifications();
        if (active != null) for (StatusBarNotification notification : active) update(notification);
    }

    @Override public void onNotificationPosted(StatusBarNotification notification) {
        update(notification);
    }

    @Override public void onNotificationRemoved(StatusBarNotification notification) {
        calls.remove(notification.getKey());
    }

    @Override public void onListenerDisconnected() {
        calls.clear();
    }

    @Override public void onDestroy() {
        calls.clear();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void update(StatusBarNotification status) {
        calls.remove(status.getKey());
        Notification notification = status.getNotification();
        if (!Notification.CATEGORY_CALL.equals(notification.category)
                || (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        String pkg = status.getPackageName();
        boolean phone = Objects.equals(pkg, getSystemService(TelecomManager.class)
                .getDefaultDialerPackage());
        String app = phone ? "Phone" : apps.get(pkg);
        if (app == null) return;

        Bundle extras = notification.extras;
        if (extras == null) return;
        boolean ongoing = Build.VERSION.SDK_INT >= 34 && extras.containsKey(Notification.EXTRA_CALL_TYPE)
                ? extras.getInt(Notification.EXTRA_CALL_TYPE) == Notification.CallStyle.CALL_TYPE_ONGOING
                : (notification.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        if (!ongoing) return;
        Object callPerson = extras.getParcelable(Notification.EXTRA_CALL_PERSON);
        String caller = callPerson instanceof Person person && person.getName() != null
                ? Recordings.safe(person.getName().toString(), UNKNOWN) : UNKNOWN;
        calls.put(status.getKey(), new ActiveCall(new Label(app, caller), phone, status.getPostTime()));
    }
}
