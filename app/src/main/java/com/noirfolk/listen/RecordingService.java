package com.noirfolk.listen;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.ArraySet;
import android.util.Log;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

public final class RecordingService extends Service {
    static final String ENABLE = "listen.ENABLE";
    static final String START = "listen.START";
    static final String TOGGLE_PAUSE = "listen.TOGGLE_PAUSE";
    static final String STOP = "listen.STOP";
    static final String DISABLE = "listen.DISABLE";
    static final String ACTIVE = "recording";
    static final String RESULTS = "results";
    static final int REMINDER_ID = 3;
    private static final int ONGOING_ID = 1;
    private static final int RESULT_ID = 2;

    record State(boolean automatic, boolean recording, boolean paused, boolean saving, String detail, String issue) { }
    static State state = new State(false, false, false, false, "", "");
    static final Set<Runnable> observers = new ArraySet<>();

    private static final class Capture {
        final MediaRecorder recorder;
        final LocalDate date;
        final CallNames.Label label;
        final boolean callBound;
        final int mode;
        Uri uri;
        boolean paused;
        boolean blocked;
        boolean receivedMic;
        final boolean labelFromCall;
        CallNames.Label detected;

        Capture(Context context, CallNames.Label label, int mode, boolean labelFromCall) {
            recorder = new MediaRecorder(context);
            date = LocalDate.now();
            this.label = label;
            callBound = CallNames.isCall(mode);
            this.mode = mode;
            this.labelFromCall = labelFromCall;
            detected = label;
        }
    }

    private AudioManager audio;
    private NotificationManager notifications;
    private Recordings files;
    private Capture capture;
    private boolean foreground;
    private boolean automatic;
    private boolean handledCall;
    private boolean destroyed;
    private String issue = "";
    private int pendingSaves;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager.OnModeChangedListener modeListener = this::onModeChanged;
    private final Runnable checkSilence = () -> {
        if (capture != null) {
            readConfiguration(capture, false);
            showState();
        }
    };
    private final Runnable confirmCallEnded = () -> {
        if (!CallNames.isCall(audio.getMode())) {
            handledCall = false;
            if (capture != null && capture.callBound) {
                finishCapture();
                showState();
                stopIfIdle();
            }
        }
    };
    private final BroadcastReceiver notificationChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (foreground && !controlsAvailable(context)) {
                automatic = false;
                finishCapture();
                issue = "Recording stopped because recorder notifications are off.";
                showState();
                stopIfIdle();
            }
        }
    };

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("listen", MODE_PRIVATE);
    }

    static void createChannels(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(ACTIVE, "Recording controls",
                NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(RESULTS, "Recording updates",
                NotificationManager.IMPORTANCE_DEFAULT));
    }

    static boolean microphoneAvailable(Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean controlsAvailable(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(ACTIVE);
        return manager.areNotificationsEnabled() && channel != null
                && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static PendingIntent openApp(Context context) {
        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override public void onCreate() {
        super.onCreate();
        audio = getSystemService(AudioManager.class);
        notifications = getSystemService(NotificationManager.class);
        files = new Recordings(this);
        createChannels(this);
        IntentFilter filter = new IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED);
        filter.addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED);
        registerReceiver(notificationChanges, filter);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean restarting = intent == null;
        if (restarting && !preferences(this).getBoolean("remind_after_restart", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String command = restarting ? ENABLE : intent.getAction();
        boolean starting = ENABLE.equals(command) || START.equals(command);
        if (!foreground && !starting) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!foreground) {
            if (!microphoneAvailable(this) || !controlsAvailable(this)) {
                issue = "Enable microphone and recorder notifications in Setup.";
                showState();
                stopSelf();
                return START_NOT_STICKY;
            }
            try {
                startForeground(ONGOING_ID, notification("Starting Listen…", ""),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } catch (IllegalStateException | SecurityException error) {
                issue = "Open Listen to start microphone capture.";
                showState();
                stopSelf();
                return START_NOT_STICKY;
            }
            foreground = true;
            audio.addOnModeChangedListener(getMainExecutor(), modeListener);
            notifications.cancel(REMINDER_ID);
        }

        if (ENABLE.equals(command)) {
            automatic = true;
            issue = "";
            preferences(this).edit().putBoolean("remind_after_restart", true).apply();
            if (restarting) handledCall = CallNames.isCall(audio.getMode());
            onModeChanged(audio.getMode());
        } else if (START.equals(command) && capture == null) {
            int mode = audio.getMode();
            String app = intent.getStringExtra("app");
            boolean inferLabel = app == null;
            CallNames.Label label = inferLabel ? CallNames.current(this, mode)
                    : new CallNames.Label(app, intent.getStringExtra("caller"));
            if (CallNames.isCall(mode)) handledCall = true;
            startCapture(label, mode, inferLabel);
        } else if (TOGGLE_PAUSE.equals(command) && capture != null) {
            togglePause();
        } else if (STOP.equals(command)) {
            finishCapture();
        } else if (DISABLE.equals(command)) {
            automatic = false;
            preferences(this).edit().putBoolean("remind_after_restart", false).apply();
        }
        showState();
        stopIfIdle();
        return automatic ? START_STICKY : START_NOT_STICKY;
    }

    private void onModeChanged(int mode) {
        main.removeCallbacks(confirmCallEnded);
        if (!CallNames.isCall(mode)) {
            main.postDelayed(confirmCallEnded, 650);
            return;
        }
        if (automatic && capture == null && !handledCall) {
            handledCall = true;
            startCapture(CallNames.current(this, mode), mode, true);
            showState();
        }
    }

    private void startCapture(CallNames.Label label, int mode, boolean labelFromCall) {
        issue = "";
        if (!controlsAvailable(this) || !microphoneAvailable(this)) {
            issue = "Enable microphone and recorder notifications in Setup.";
            return;
        }
        Capture next = new Capture(this, label, mode, labelFromCall && CallNames.isCall(mode));
        try {
            next.uri = files.begin(next.date, label);
            MediaRecorder recorder = next.recorder;
            try (ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(next.uri, "w")) {
                if (descriptor == null) throw new IOException("Recording file could not be opened");
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioChannels(1);
                recorder.setAudioSamplingRate(24000);
                recorder.setAudioEncodingBitRate(48000);
                recorder.setOutputFile(descriptor.getFileDescriptor());
                recorder.setOnErrorListener((source, what, extra) -> {
                    if (capture == next) {
                        finishCapture();
                        report("Microphone capture ended early.");
                        showState();
                        stopIfIdle();
                    }
                });
                recorder.registerAudioRecordingCallback(getMainExecutor(), new AudioManager.AudioRecordingCallback() {
                    @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                        if (capture == next) readConfiguration(next, true);
                    }
                });
                recorder.prepare();
                recorder.start();
                capture = next;
            }
            main.postDelayed(checkSilence, 800);
        } catch (IOException | RuntimeException error) {
            if (capture == next) capture = null;
            next.recorder.release();
            discard(next.uri);
            Log.w("Listen", "Could not start microphone capture", error);
            report("Could not start microphone capture. Android or another app may be using the mic.");
        }
    }

    private void readConfiguration(Capture active, boolean refresh) {
        if (active.paused) return;
        AudioRecordingConfiguration config = active.recorder.getActiveRecordingConfiguration();
        if (config == null) return;
        boolean blocked = config.isClientSilenced();
        if (!blocked) active.receivedMic = true;
        if (blocked != active.blocked) {
            active.blocked = blocked;
            if (refresh) showState();
        }
    }

    private void togglePause() {
        Capture active = capture;
        try {
            if (active.paused) active.recorder.resume();
            else {
                readConfiguration(active, false);
                active.recorder.pause();
            }
            active.paused = !active.paused;
            if (!active.paused) {
                main.removeCallbacks(checkSilence);
                main.postDelayed(checkSilence, 500);
            }
        } catch (RuntimeException error) {
            report("Could not change the recording state.");
        }
    }

    private void finishCapture() {
        Capture ending = capture;
        if (ending == null) return;
        capture = null;
        main.removeCallbacks(checkSilence);
        CallNames.Label label = bestLabel(ending);
        boolean stopped = false;
        try {
            ending.recorder.stop();
            stopped = true;
        } catch (RuntimeException error) {
            Log.w("Listen", "Could not finalize microphone capture", error);
        } finally {
            ending.recorder.release();
        }
        if (!stopped || (ending.blocked && !ending.receivedMic)) {
            discard(ending.uri);
            report(stopped ? "Android muted the microphone during this call. Nothing was saved."
                    : "The recording was too short or interrupted. Nothing was saved.");
            return;
        }

        pendingSaves++;
        Recordings.IO.execute(() -> {
            String problem = null;
            try {
                files.publish(ending.uri, ending.date, label, !label.equals(ending.label));
            } catch (IOException | RuntimeException error) {
                Log.w("Listen", "Could not save recording", error);
                discard(ending.uri);
                problem = "Could not save the recording to shared storage.";
            }
            String failure = problem;
            main.post(() -> {
                if (destroyed) {
                    notifyObservers();
                    return;
                }
                pendingSaves--;
                if (failure != null) report(failure);
                showState();
                stopIfIdle();
            });
        });
    }

    private CallNames.Label bestLabel(Capture active) {
        if (!active.labelFromCall || !CallNames.isCall(audio.getMode())) return active.detected;
        CallNames.Label fresh = CallNames.current(this, active.mode);
        if (!fresh.caller().equals(CallNames.UNKNOWN)
                || (active.detected.caller().equals(CallNames.UNKNOWN)
                    && !fresh.app().equals("Internet call"))) {
            active.detected = fresh;
        }
        return active.detected;
    }

    private void discard(Uri uri) {
        try {
            files.discard(uri);
        } catch (RuntimeException error) {
            Log.w("Listen", "Could not discard pending recording", error);
        }
    }

    private void showState() {
        String title = "";
        String detail = "";
        if (capture != null) {
            title = capture.paused ? "Recording paused" : capture.blocked ? "Microphone blocked" : "Recording microphone";
            CallNames.Label label = bestLabel(capture);
            if (capture.blocked && !capture.paused) detail = "Android muted Listen’s microphone";
            else if (!label.caller().equals(CallNames.UNKNOWN)) detail = label.app() + " · " + label.caller();
            else if (!label.app().equals("Microphone")) detail = label.app();
        } else if (pendingSaves > 0) {
            title = "Saving recording";
        } else if (automatic) {
            title = "Automatic recording on";
            detail = issue.isEmpty() ? "Waiting for a call" : issue;
        }
        state = new State(automatic, capture != null, capture != null && capture.paused, pendingSaves > 0,
                title + (detail.isEmpty() ? "" : "\n" + detail), issue);
        if (foreground) notifications.notify(ONGOING_ID, notification(title, detail));
        notifyObservers();
    }

    private void notifyObservers() {
        List.copyOf(observers).forEach(Runnable::run);
    }

    private Notification notification(String title, String detail) {
        Notification.Builder builder = new Notification.Builder(this, ACTIVE)
                .setSmallIcon(R.drawable.ic_record_status)
                .setContentTitle(title)
                .setContentText(detail)
                .setContentIntent(openApp(this))
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (capture != null) {
            action(builder, capture.paused ? "Resume" : "Pause", TOGGLE_PAUSE, 11);
            action(builder, "Stop", STOP, 12);
        } else if (automatic) {
            action(builder, "Start", START, 10);
            action(builder, "Turn off", DISABLE, 13);
        }
        return builder.build();
    }

    private void action(Notification.Builder builder, String label, String command, int request) {
        Intent intent = new Intent(this, RecordingService.class).setAction(command);
        PendingIntent pending = START.equals(command)
                ? PendingIntent.getForegroundService(this, request, intent, PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getService(this, request, intent, PendingIntent.FLAG_IMMUTABLE);
        builder.addAction(new Notification.Action.Builder(null, label, pending).build());
    }

    private void report(String problem) {
        issue = problem;
        if (notifications.areNotificationsEnabled()) {
            notifications.notify(RESULT_ID, new Notification.Builder(this, RESULTS)
                    .setSmallIcon(R.drawable.ic_record_status)
                    .setContentTitle("Listen recording update")
                    .setContentText(problem)
                    .setStyle(new Notification.BigTextStyle().bigText(problem))
                    .setContentIntent(openApp(this))
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .build());
        }
    }

    private void stopIfIdle() {
        if (automatic || capture != null || pendingSaves != 0) return;
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        destroyed = true;
        audio.removeOnModeChangedListener(modeListener);
        unregisterReceiver(notificationChanges);
        main.removeCallbacks(confirmCallEnded);
        automatic = false;
        foreground = false;
        finishCapture();
        showState();
        super.onDestroy();
    }
}
