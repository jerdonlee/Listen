package com.noirfolk.listen;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = 0xFFF6F3EF;
    private static final int INK = 0xFF221C19;
    private static final int MUTED = 0xFF665852;
    private static final int ACCENT = 0xFF9B382B;
    private static final int TINT = 0xFFF2E5DE;
    private static final int LINE = 0xFFE8DED7;
    private static final int PICK_AUDIO = 20;
    private static final int UPDATE_ACCESS = 23;
    private static final AudioAttributes PLAYBACK_AUDIO = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changes = () -> {
        updateRecorder();
        refreshLibrary();
    };
    private final Runnable updateChanged = this::updateSettings;
    private final Runnable playbackTick = new Runnable() {
        @Override public void run() {
            if (player == null || !prepared || !player.isPlaying()) return;
            showPosition(player.getCurrentPosition());
            main.postDelayed(this, 250);
        }
    };

    private Recordings files;
    private ListView library;
    private LinearLayout controlCard;
    private LinearLayout playerCard;
    private RecordingsAdapter adapter;
    private List<Recordings.Entry> entries = List.of();
    private AlertDialog permissionDialog;
    private LinearLayout permissionRows;
    private AlertDialog settingsDialog;
    private Button updateButton;
    private TextView updateDetail;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private MediaPlayer player;
    private Recordings.Entry selected;
    private TextView elapsed;
    private Button playButton;
    private SeekBar position;
    private boolean prepared;
    private boolean seeking;
    private int volume;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        audio = getSystemService(AudioManager.class);
        files = new Recordings(this);
        volume = RecordingService.preferences(this).getInt("playback_volume", 100);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        RecordingService.createChannels(this);
        createUi();
        if (saved == null) handleSharedAudio(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleSharedAudio(intent);
    }

    @Override protected void onStart() {
        super.onStart();
        RecordingService.observers.add(changes);
        Updates.observers.add(updateChanged);
    }

    @Override protected void onResume() {
        super.onResume();
        updateRecorder();
        refreshLibrary();
        refreshPermissions();
        updateSettings();
        startIncomingRecording();
        if (ready() && RecordingService.automaticRequested(this)) {
            command(RecordingService.ENABLE, null);
        }
        if (!setupComplete() && !RecordingService.preferences(this).getBoolean("setup_dismissed", false)
                && permissionDialog == null && !Intent.ACTION_SEND.equals(getIntent().getAction())) {
            showPermissions();
        }
    }

    @Override protected void onStop() {
        pausePlayback();
        RecordingService.observers.remove(changes);
        Updates.observers.remove(updateChanged);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (permissionDialog != null) permissionDialog.dismiss();
        if (settingsDialog != null) settingsDialog.dismiss();
        closePlayer();
        super.onDestroy();
    }

    private void createUi() {
        library = new ListView(this);
        library.setBackgroundColor(BACKGROUND);
        library.setDivider(null);
        library.setClipToPadding(false);
        library.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(dp(20) + bars.left, bars.top + dp(16),
                    dp(20) + bars.right, bars.bottom + dp(16));
            return insets;
        });
        LinearLayout header = column();
        LinearLayout brand = row();
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_listen);
        brand.addView(icon, new LinearLayout.LayoutParams(dp(42), dp(42)));
        TextView name = text("Listen", 36, INK, true);
        LinearLayout.LayoutParams nameSize = new LinearLayout.LayoutParams(0, -2, 1);
        nameSize.leftMargin = dp(10);
        brand.addView(name, nameSize);
        brand.addView(button("Settings", false, this::showSettings));
        header.addView(brand);
        space(header, 18);

        controlCard = card(TINT);
        header.addView(controlCard);
        playerCard = card(Color.WHITE);
        LinearLayout.LayoutParams playerSize = new LinearLayout.LayoutParams(-1, -2);
        playerSize.topMargin = dp(14);
        header.addView(playerCard, playerSize);
        playerCard.setVisibility(View.GONE);

        space(header, 20);
        LinearLayout libraryHeader = row();
        libraryHeader.addView(text("Recordings", 24, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        libraryHeader.addView(button("Import", false, this::pickAudio));
        header.addView(libraryHeader);
        header.addView(text("Recordings/Listen", 13, MUTED, false));
        space(header, 10);

        library.addHeaderView(header, null, false);
        adapter = new RecordingsAdapter();
        library.setAdapter(adapter);
        setContentView(library);
    }

    private void updateRecorder() {
        RecordingService.State state = RecordingService.state;
        if (state.recording()) pausePlayback();
        controlCard.removeAllViews();
        String[] status = state.detail().split("\n", 2);
        String title = status[0].isEmpty() ? "Automatic recording off" : status[0];
        controlCard.addView(text(title, 21, INK, true));
        space(controlCard, 4);
        if (status.length == 2) {
            controlCard.addView(text(status[1], 14, MUTED, false));
            space(controlCard, 4);
        }
        if (!state.recording() && status[0].isEmpty()) {
            controlCard.addView(text(state.issue().isEmpty()
                    ? "Starts when Listen detects a phone or internet call." : state.issue(), 14, MUTED, false));
        }

        space(controlCard, 12);
        LinearLayout actions = row();
        if (state.recording()) {
            addAction(actions, button(state.paused() ? "Resume" : "Pause", true,
                    () -> command(RecordingService.TOGGLE_PAUSE, null)));
            addAction(actions, button("Stop", false, () -> command(RecordingService.STOP, null)));
        } else {
            if (!state.automatic()) {
                addAction(actions, button("Enable auto", true, this::confirmAuto));
            } else {
                addAction(actions, button("Turn off auto", false,
                        () -> command(RecordingService.DISABLE, null)));
            }
            addAction(actions, button("Record now", false, this::manualRecord));
        }
        controlCard.addView(actions);
    }

    private boolean ready() {
        return RecordingService.microphoneAvailable(this) && RecordingService.controlsAvailable(this);
    }

    private boolean setupComplete() {
        return ready() && IncomingCalls.permissionGranted(this)
                && IncomingCalls.promptsAvailable(this) && batteryOptimizationOff();
    }

    private void confirmAuto() {
        if (!ready()) {
            showPermissions();
            return;
        }
        String message = "Listen uses the microphone when Android signals a call. "
                + "Android may require you to open Listen during the call. "
                + "Tell everyone on the call before recording.";
        if (!batteryOptimizationOff()) {
            message += "\n\nAllow background battery use in Recording setup to help Listen keep detecting calls.";
        }
        new AlertDialog.Builder(this)
                .setTitle("Enable automatic recording?")
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Enable", (dialog, which) -> command(RecordingService.ENABLE, null))
                .show();
    }

    private void manualRecord() {
        if (!ready()) {
            showPermissions();
            return;
        }
        CallNames.Label guess = CallNames.current(this, audio.getMode());
        editLabels("Record microphone", "Use speakerphone to try capturing the other voice. Tell everyone on the call before recording.",
                guess, "Start", label -> command(RecordingService.START, label));
    }

    private void startIncomingRecording() {
        Intent request = getIntent();
        if (!IncomingCalls.RECORD.equals(request.getAction())) return;
        String session = request.getStringExtra(IncomingCalls.SESSION);
        request.setAction(null).removeExtra(IncomingCalls.SESSION);
        if (!IncomingCalls.isActive(this, session)) {
            toast("This incoming call is no longer active.");
            return;
        }
        command(RecordingService.START_INCOMING, null, session);
    }

    private void command(String action, CallNames.Label label) {
        command(action, label, null);
    }

    private void command(String action, CallNames.Label label, String session) {
        Intent intent = new Intent(this, RecordingService.class).setAction(action);
        if (label != null) intent.putExtra("app", label.app()).putExtra("caller", label.caller());
        if (session != null) intent.putExtra(IncomingCalls.SESSION, session);
        try {
            if (RecordingService.ENABLE.equals(action) || RecordingService.START.equals(action)
                    || RecordingService.START_INCOMING.equals(action)) {
                if (!ready()) {
                    showPermissions();
                    return;
                }
                pausePlayback();
            }
            startService(intent);
        } catch (IllegalStateException | SecurityException error) {
            toast("Android could not start the recorder.");
        }
    }

    private void showSettings() {
        if (settingsDialog != null) return;
        LinearLayout settings = column();
        settings.setPadding(dp(20), dp(8), dp(20), dp(12));
        settings.addView(text("Recording", 16, INK, true));
        space(settings, 6);
        settings.addView(button("Recording permissions", false, this::showPermissions));
        space(settings, 20);
        settings.addView(text("App updates", 16, INK, true));
        updateDetail = text("", 14, MUTED, false);
        settings.addView(updateDetail);
        space(settings, 6);
        updateButton = button("", false, this::activateUpdate);
        settings.addView(updateButton);

        settingsDialog = new AlertDialog.Builder(this)
                .setTitle("Settings")
                .setView(settings)
                .setPositiveButton("Done", null)
                .create();
        settingsDialog.setOnDismissListener(dialog -> {
            settingsDialog = null;
            updateButton = null;
            updateDetail = null;
        });
        Updates.restore(this);
        updateSettings();
        settingsDialog.show();
    }

    private void updateSettings() {
        if (updateButton == null) return;
        Updates.Status status = Updates.status;
        updateButton.setText(status.step().button);
        updateButton.setEnabled(!status.busy());
        String installed = getString(R.string.installed_version, BuildConfig.VERSION_NAME);
        updateDetail.setText(status.detail().isEmpty() ? installed
                : getString(R.string.update_detail, installed, status.detail()));
    }

    private void activateUpdate() {
        switch (Updates.status.step()) {
            case CHECK -> Updates.check(this);
            case DOWNLOAD -> Updates.download(this);
            case INSTALL -> installUpdate();
            case CHECKING, DOWNLOADING -> { }
        }
    }

    private void installUpdate() {
        if (Updates.status.step() != Updates.Step.INSTALL) return;
        RecordingService.State recording = RecordingService.state;
        if (recording.recording() || recording.saving()) {
            toast("Finish recording before installing the update.");
            return;
        }
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())), UPDATE_ACCESS);
                return;
            }
            Uri apk = Updates.installUri(this);
            Intent installer = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(apk, UpdateProvider.MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            installer.setClipData(ClipData.newRawUri("Listen update", apk));
            startActivity(installer);
        } catch (ActivityNotFoundException | SecurityException error) {
            toast("Android’s package installer is unavailable.");
        }
    }

    private void showPermissions() {
        if (permissionDialog != null) return;
        permissionRows = column();
        permissionRows.setPadding(dp(20), dp(8), dp(20), dp(4));
        ScrollView permissionScroll = new ScrollView(this);
        permissionScroll.addView(permissionRows);
        permissionDialog = new AlertDialog.Builder(this)
                .setTitle("Recording setup")
                .setView(permissionScroll)
                .setCancelable(false)
                .setNegativeButton("Close", (dialog, which) -> RecordingService.preferences(this)
                        .edit().putBoolean("setup_dismissed", true).apply())
                .create();
        permissionDialog.setOnDismissListener(dialog -> {
            permissionDialog = null;
            permissionRows = null;
        });
        populatePermissions();
        permissionDialog.show();
    }

    private void refreshPermissions() {
        if (permissionDialog == null) return;
        if (setupComplete() && permissionRows.getTag() == Boolean.FALSE) permissionDialog.dismiss();
        else populatePermissions();
    }

    private void populatePermissions() {
        permissionRows.removeAllViews();
        permissionRows.setTag(setupComplete());
        permissionRow("Microphone", "Records audio from this device’s microphone.",
                RecordingService.microphoneAvailable(this), this::requestMicrophone);
        permissionRow("Notifications", "Shows Record call after you answer and controls during recording.",
                RecordingService.controlsAvailable(this) && IncomingCalls.promptsAvailable(this),
                this::requestNotifications);
        permissionRow("Phone state", "Detects incoming cellular calls for the Record call button.",
                IncomingCalls.permissionGranted(this), this::requestPhoneState);
        permissionRow("Ignore battery optimization",
                "Allow background battery use to help Listen keep detecting calls.",
                batteryOptimizationOff(), this::requestBatteryExemption);
        permissionRow("Call labels · optional",
                "Uses call notifications from supported apps to name your recordings.",
                CallNames.enabled(this), this::requestCallLabels);
    }

    private void permissionRow(String title, String detail, boolean granted, Runnable request) {
        LinearLayout heading = row();
        heading.addView(text(title, 16, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        if (granted) heading.addView(text("Enabled", 13, MUTED, false));
        else heading.addView(button("Enable", false, request));
        permissionRows.addView(heading);
        permissionRows.addView(text(detail, 14, MUTED, false));
        space(permissionRows, 12);
    }

    private void requestMicrophone() {
        requestPermission(Manifest.permission.RECORD_AUDIO, 21,
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    private void requestPhoneState() {
        requestPermission(Manifest.permission.READ_PHONE_STATE, 24,
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    private void requestNotifications() {
        Intent appSettings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermission(Manifest.permission.POST_NOTIFICATIONS, 22, appSettings);
        } else if (getSystemService(android.app.NotificationManager.class).areNotificationsEnabled()) {
            String channel = RecordingService.controlsAvailable(this) ? IncomingCalls.CHANNEL : RecordingService.ACTIVE;
            openSettings(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, channel));
        } else openSettings(appSettings);
    }

    private void requestPermission(String permission, int code, Intent settings) {
        var prefs = RecordingService.preferences(this);
        if (prefs.getBoolean(permission, false) && !shouldShowRequestPermissionRationale(permission)) {
            openSettings(settings);
        } else {
            prefs.edit().putBoolean(permission, true).apply();
            requestPermissions(new String[]{permission}, code);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        refreshPermissions();
        updateRecorder();
    }

    private void requestCallLabels() {
        openSettings(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        new ComponentName(this, CallNames.class).flattenToString()));
    }

    private boolean batteryOptimizationOff() {
        return getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
    }

    private void requestBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException | SecurityException error) {
            openSettings(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void openSettings(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException error) {
            toast("This settings page is unavailable on your device.");
        }
    }

    private void pickAudio() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("audio/*")
                .addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(intent, PICK_AUDIO);
        } catch (ActivityNotFoundException error) {
            toast("No audio file picker is available.");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_AUDIO && result == RESULT_OK && data != null) {
            promptImport(data.getData(), data.getType());
        } else if (request == UPDATE_ACCESS && getPackageManager().canRequestPackageInstalls()) {
            installUpdate();
        }
    }

    @SuppressWarnings("deprecation")
    private void handleSharedAudio(Intent intent) {
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        Uri uri = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                : intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri == null && intent.getClipData() != null && intent.getClipData().getItemCount() == 1) {
            uri = intent.getClipData().getItemAt(0).getUri();
        }
        promptImport(uri, intent.getType());
    }

    private void promptImport(Uri uri, String mime) {
        if (uri == null || !"content".equals(uri.getScheme())) {
            toast("Choose an audio file from an app or from Files.");
            return;
        }
        Recordings.IO.execute(() -> {
            try {
                String name = files.importTitle(uri);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    editLabels("Import recording", "A copy will be saved in Recordings/Listen.",
                            new CallNames.Label("Imported", name), "Import",
                            label -> changeFile(() -> files.importAudio(uri, mime, label), "Recording imported",
                                    "Could not import this audio file."));
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> toast("Could not read this audio file."));
            }
        });
    }

    private void editLabels(String title, String message, CallNames.Label current, String action,
                            Consumer<CallNames.Label> apply) {
        LinearLayout fields = column();
        fields.setPadding(dp(20), dp(8), dp(20), dp(4));
        if (message != null) {
            fields.addView(text(message, 14, MUTED, false));
            space(fields, 8);
        }
        TextView appLabel = text("App used", 13, MUTED, true);
        AutoCompleteTextView app = new AutoCompleteTextView(this);
        app.setId(View.generateViewId());
        appLabel.setLabelFor(app.getId());
        app.setSingleLine(true);
        app.setThreshold(1);
        app.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        app.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        app.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line,
                new String[]{"Phone", "Messenger", "WhatsApp", "Viber", "Google Meet", "Signal", "Telegram"}));
        app.setText(current.app(), false);
        fields.addView(appLabel);
        fields.addView(app);

        TextView callerLabel = text("Caller name", 13, MUTED, true);
        EditText caller = new EditText(this);
        caller.setId(View.generateViewId());
        callerLabel.setLabelFor(caller.getId());
        caller.setSingleLine(true);
        caller.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        caller.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        caller.setText(current.caller());
        fields.addView(callerLabel);
        fields.addView(caller);
        fields.setFocusableInTouchMode(true);
        fields.requestFocus();

        new AlertDialog.Builder(this).setTitle(title).setView(fields)
                .setNegativeButton("Cancel", null).setPositiveButton(action, (dialog, which) ->
                        apply.accept(new CallNames.Label(
                                Recordings.safe(app.getText().toString(), "Unknown app"),
                                Recordings.safe(caller.getText().toString(), CallNames.UNKNOWN))))
                .show();
    }

    private interface FileChange { void run() throws IOException; }

    private void changeFile(FileChange change, String success, String failure) {
        Recordings.IO.execute(() -> {
            String result;
            try {
                change.run();
                result = success;
            } catch (IOException | RuntimeException error) {
                result = failure;
            }
            String message = result;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                toast(message);
                refreshLibrary();
            });
        });
    }

    private void refreshLibrary() {
        Recordings.IO.execute(() -> {
            try {
                List<Recordings.Entry> updated = files.list();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    entries = updated;
                    adapter.notifyDataSetChanged();
                    if (selected != null) {
                        Recordings.Entry current = updated.stream()
                                .filter(entry -> entry.uri().equals(selected.uri())).findFirst().orElse(null);
                        if (current == null) closePlayer();
                        else if (!current.equals(selected)) {
                            selected = current;
                            renderPlayer();
                        }
                    }
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> toast("Could not load recordings."));
            }
        });
    }

    private void share(Recordings.Entry entry) {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType(entry.mime() == null ? "audio/*" : entry.mime())
                .putExtra(Intent.EXTRA_STREAM, entry.uri())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newUri(getContentResolver(), entry.name(), entry.uri()));
        startActivity(Intent.createChooser(send, "Share recording"));
    }

    private void loadPlayer(Recordings.Entry entry) {
        if (RecordingService.state.recording()) {
            toast("Stop recording before playing audio.");
            return;
        }
        closePlayer();
        selected = entry;
        MediaPlayer media = new MediaPlayer();
        player = media;
        renderPlayer();
        library.setSelection(0);
        try {
            media.setAudioAttributes(PLAYBACK_AUDIO);
            media.setDataSource(this, entry.uri());
            media.setOnPreparedListener(readyPlayer -> {
                if (player != readyPlayer) return;
                prepared = true;
                renderPlayer();
                if (hasWindowFocus() && !RecordingService.state.recording()) startPlayback();
            });
            media.setOnCompletionListener(ended -> {
                pausePlayback();
                showPosition(ended.getDuration());
            });
            media.setOnErrorListener((failed, what, extra) -> {
                closePlayer();
                toast("Could not play this audio file.");
                return true;
            });
            media.prepareAsync();
        } catch (IOException | RuntimeException error) {
            closePlayer();
            toast("Could not open this recording.");
        }
    }

    private void renderPlayer() {
        playerCard.removeAllViews();
        playerCard.setVisibility(View.VISIBLE);
        LinearLayout heading = row();
        heading.addView(text(selected.caller(), 19, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        heading.addView(button("Close", false, this::closePlayer));
        playerCard.addView(heading);

        position = new SeekBar(this);
        position.setContentDescription("Playback position");
        position.setEnabled(prepared);
        position.setMax(prepared ? player.getDuration() : 1);
        position.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) { seeking = false; }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && prepared) {
                    player.seekTo(value);
                    elapsed.setText(playbackTime(value));
                }
            }
        });
        playerCard.addView(position);
        LinearLayout playRow = row();
        boolean playing = prepared && player.isPlaying();
        playButton = button(playing ? "Pause" : "Play", true, () -> {
            if (player.isPlaying()) pausePlayback();
            else startPlayback();
        });
        playButton.setEnabled(prepared);
        playRow.addView(playButton);
        elapsed = text(prepared ? playbackTime(player.getCurrentPosition()) : "Opening audio…", 14, MUTED, false);
        LinearLayout.LayoutParams elapsedSize = new LinearLayout.LayoutParams(-2, -2);
        elapsedSize.leftMargin = dp(10);
        playRow.addView(elapsed, elapsedSize);
        playerCard.addView(playRow);
        if (prepared) showPosition(player.getCurrentPosition());

        space(playerCard, 6);
        TextView volumeLabel = text(getString(R.string.playback_volume, volume), 14, INK, true);
        playerCard.addView(volumeLabel);
        SeekBar gain = new SeekBar(this);
        gain.setContentDescription("Playback volume");
        gain.setMax(100);
        gain.setProgress(volume);
        gain.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { saveVolume(); }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                volume = value;
                volumeLabel.setText(getString(R.string.playback_volume, volume));
                if (prepared) setGain();
                if (fromUser && !bar.isPressed()) saveVolume();
            }
        });
        playerCard.addView(gain);
    }

    private void startPlayback() {
        if (RecordingService.state.recording()) {
            toast("Stop recording before playing audio.");
            return;
        }
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(PLAYBACK_AUDIO)
                .setOnAudioFocusChangeListener(change -> { if (change < 0) pausePlayback(); }, main)
                .setWillPauseWhenDucked(true)
                .build();
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focus = null;
            toast("Playback is unavailable while another app is using audio.");
            return;
        }
        if (position.getProgress() >= player.getDuration()) player.seekTo(0);
        setGain();
        player.start();
        playButton.setText(R.string.pause);
        main.removeCallbacks(playbackTick);
        main.post(playbackTick);
    }

    private void setGain() {
        player.setVolume(volume / 100f, volume / 100f);
    }

    private void saveVolume() {
        RecordingService.preferences(this).edit().putInt("playback_volume", volume).apply();
    }

    private void pausePlayback() {
        main.removeCallbacks(playbackTick);
        if (prepared && player != null && player.isPlaying()) player.pause();
        if (playButton != null) playButton.setText(R.string.play);
        if (focus != null) audio.abandonAudioFocusRequest(focus);
        focus = null;
    }

    private void closePlayer() {
        pausePlayback();
        if (player != null) player.release();
        player = null;
        prepared = false;
        seeking = false;
        selected = null;
        if (playerCard != null) {
            playerCard.removeAllViews();
            playerCard.setVisibility(View.GONE);
        }
    }

    private void showPosition(int millis) {
        if (seeking) return;
        position.setProgress(millis);
        elapsed.setText(playbackTime(millis));
    }

    private String playbackTime(int millis) {
        return time(millis) + " / " + time(player.getDuration());
    }

    private static String time(long millis) {
        long seconds = millis / 1000;
        if (seconds >= 3600) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        }
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private final class RecordingsAdapter extends BaseAdapter {
        @Override public int getCount() { return Math.max(1, entries.size()); }
        @Override public Recordings.Entry getItem(int index) { return entries.isEmpty() ? null : entries.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public boolean isEnabled(int index) { return false; }

        @Override public View getView(int index, View recycled, ViewGroup parent) {
            LinearLayout cell = column();
            cell.setPadding(0, 0, 0, dp(10));
            LinearLayout item = card(Color.WHITE);
            cell.addView(item);
            Recordings.Entry entry = getItem(index);
            if (entry == null) {
                item.addView(text("No recordings yet", 17, INK, true));
                space(item, 4);
                item.addView(text("Record audio or import a call recording.", 14, MUTED, false));
                return cell;
            }
            TextView caller = text(entry.caller(), 18, INK, true);
            caller.setMaxLines(2);
            caller.setEllipsize(TextUtils.TruncateAt.END);
            item.addView(caller);
            String duration = entry.duration() > 0 ? "   ·   " + time(entry.duration()) : "";
            item.addView(text(entry.date() + "   ·   " + entry.app() + duration, 14, MUTED, false));
            space(item, 8);
            LinearLayout actions = row();
            addAction(actions, button("Play", true, () -> loadPlayer(entry)));
            addAction(actions, button("Share", false, () -> share(entry)));
            addAction(actions, button("Rename", false, () ->
                    editLabels("Rename recording", null, new CallNames.Label(entry.app(), entry.caller()),
                            "Save", label -> changeFile(() -> files.rename(entry, label),
                                    "Recording renamed", "Could not rename this recording."))));
            item.addView(actions);
            return cell;
        }
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private LinearLayout card(int fill) {
        LinearLayout view = column();
        view.setPadding(dp(16), dp(14), dp(16), dp(14));
        view.setBackground(shape(fill, 20, fill == Color.WHITE ? LINE : fill));
        return view;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String title, boolean primary, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setTextSize(14);
        button.setTextColor(primary ? Color.WHITE : ACCENT);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setPadding(dp(10), dp(6), dp(10), dp(6));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x33FFFFFF : 0x229B382B),
                shape(primary ? ACCENT : 0x00FFFFFF, 12, primary ? ACCENT : LINE), null));
        button.setStateListAnimator(null);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void addAction(LinearLayout row, Button button) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() > 0) size.leftMargin = dp(8);
        row.addView(button, size);
    }

    private GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        shape.setStroke(dp(1), stroke);
        return shape;
    }

    private void space(LinearLayout parent, int height) {
        parent.addView(new View(this), new LinearLayout.LayoutParams(1, dp(height)));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
