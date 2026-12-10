package com.noirfolk.listen;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.ArraySet;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

final class Updates {
    private static final String RELEASES = "https://github.com/jerdonlee/Listen/releases/";
    private static final String MANIFEST = "listen-update.json";
    private static final String SIGNATURE = "listen-update.sig";
    static final String APK = "Listen.apk";
    private static final long MAX_APK_BYTES = 24L * 1024 * 1024;
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}");
    private static final Pattern SHA256 = Pattern.compile("[a-fA-F0-9]{64}");
    private static final Set<String> DOWNLOAD_HOSTS = Set.of(
            "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com");
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final Set<Runnable> observers = new ArraySet<>();

    enum Step {
        CHECK("Check for updates"), CHECKING("Checking…"), DOWNLOAD("Download"),
        DOWNLOADING("Downloading…"), INSTALL("Install update");

        final String button;

        Step(String button) { this.button = button; }
    }

    record Status(Step step, String detail) {
        boolean busy() { return step == Step.CHECKING || step == Step.DOWNLOADING; }
    }

    private record Release(String version, long code, byte[] sha256) { }

    static Status status = new Status(Step.CHECK, "");
    private static Release available;
    private static boolean restored;

    private Updates() { }

    static File readyPackage(Context context) {
        return new File(context.getFilesDir(), APK);
    }

    static Uri installUri(Context context) {
        return Uri.parse("content://" + context.getPackageName() + ".update/" + APK);
    }

    static void restore(Context context) {
        if (restored) return;
        restored = true;
        Context app = context.getApplicationContext();
        File ready = readyPackage(app);
        if (!ready.isFile()) return;

        show(Step.CHECKING, "Checking the saved download…");
        IO.execute(() -> {
            PackageInfo saved = compatibleArchive(app, ready);
            if (saved == null || saved.getLongVersionCode() <= BuildConfig.VERSION_CODE) {
                ready.delete();
                MAIN.post(() -> show(Step.CHECK, ""));
            } else {
                MAIN.post(() -> show(Step.INSTALL, "Listen " + saved.versionName + " is ready to install."));
            }
        });
    }

    static void check(Context context) {
        if (status.busy()) return;
        Context app = context.getApplicationContext();
        available = null;
        show(Step.CHECKING, "Checking GitHub Releases…");
        IO.execute(() -> {
            try {
                Release release = latest(app);
                MAIN.post(() -> {
                    available = release;
                    if (release == null) show(Step.CHECK, "You’re up to date.");
                    else show(Step.DOWNLOAD, "Listen " + release.version() + " is available.");
                });
            } catch (Exception error) {
                Log.w("ListenUpdate", "Could not verify the update feed", error);
                MAIN.post(() -> show(Step.CHECK, "Could not verify the update feed. Try again."));
            }
        });
    }

    static void download(Context context) {
        if (status.busy() || available == null) return;
        Release release = available;
        Context app = context.getApplicationContext();
        show(Step.DOWNLOADING, "Downloading Listen " + release.version() + "…");
        IO.execute(() -> {
            try {
                downloadPackage(app, release);
                MAIN.post(() -> {
                    available = null;
                    show(Step.INSTALL, "Listen " + release.version() + " is ready to install.");
                });
            } catch (Exception error) {
                Log.w("ListenUpdate", "Could not download and verify the update", error);
                MAIN.post(() -> {
                    available = null;
                    show(Step.CHECK, "Could not download or verify the update. Try again.");
                });
            }
        });
    }

    private static void show(Step step, String detail) {
        status = new Status(step, detail);
        List.copyOf(observers).forEach(Runnable::run);
    }

    private static Release latest(Context context) throws Exception {
        byte[] manifest = smallDownload(RELEASES + "latest/download/" + MANIFEST, 16384);
        JSONObject metadata = new JSONObject(new String(manifest, StandardCharsets.UTF_8));
        String version = metadata.getString("version");
        if (!VERSION.matcher(version).matches()) throw new IOException("Invalid release version");

        byte[] signature = smallDownload(tagged(version) + SIGNATURE, 1024);
        byte[] key;
        try (InputStream input = context.getResources().openRawResource(R.raw.listen_update_key)) {
            key = readLimited(input, 2048);
        }
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(key)));
        verifier.update(manifest);
        if (!verifier.verify(signature)) throw new SecurityException("Release signature failed");

        long code = metadata.getLong("androidVersionCode");
        String hash = metadata.getString("androidSha256");
        if (code < 1 || !SHA256.matcher(hash).matches()) throw new IOException("Invalid update metadata");
        if (code <= BuildConfig.VERSION_CODE) return null;
        byte[] digest = new byte[32];
        for (int index = 0; index < digest.length; index++) {
            digest[index] = (byte) Integer.parseInt(hash.substring(index * 2, index * 2 + 2), 16);
        }
        return new Release(version, code, digest);
    }

    private static void downloadPackage(Context context, Release release) throws Exception {
        File partial = new File(context.getFilesDir(), "listen-update.partial.apk");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            HttpsURLConnection connection = open(tagged(release.version()) + APK, MAX_APK_BYTES);
            try (InputStream input = connection.getInputStream();
                 OutputStream output = Files.newOutputStream(partial.toPath())) {
                byte[] buffer = new byte[32768];
                long received = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    received += count;
                    if (received > MAX_APK_BYTES) throw new IOException("Update is too large");
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
            } finally {
                connection.disconnect();
            }
            if (!MessageDigest.isEqual(release.sha256(), digest.digest())) {
                throw new SecurityException("APK checksum failed");
            }
            PackageInfo checked = compatibleArchive(context, partial);
            if (checked == null || checked.getLongVersionCode() != release.code()
                    || !release.version().equals(checked.versionName)) {
                throw new SecurityException("Installed app and advertised update do not match");
            }
            Files.move(partial.toPath(), readyPackage(context).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            partial.delete();
        }
    }

    private static PackageInfo compatibleArchive(Context context, File file) {
        PackageManager manager = context.getPackageManager();
        try {
            PackageInfo candidate = manager.getPackageArchiveInfo(file.getAbsolutePath(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            if (candidate == null || !context.getPackageName().equals(candidate.packageName)
                    || candidate.signingInfo == null || candidate.signingInfo.hasMultipleSigners()) return null;
            PackageInfo installed = manager.getPackageInfo(context.getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            if (installed.signingInfo == null || installed.signingInfo.hasMultipleSigners()) return null;
            return Arrays.asList(candidate.signingInfo.getSigningCertificateHistory())
                    .containsAll(Arrays.asList(installed.signingInfo.getApkContentsSigners())) ? candidate : null;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            Log.w("ListenUpdate", "Could not verify APK identity", error);
            return null;
        }
    }

    private static String tagged(String version) {
        return RELEASES + "download/v" + version + "/";
    }

    private static HttpsURLConnection open(String url, long limit) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setUseCaches(false);
        try {
            int status = connection.getResponseCode();
            URL target = connection.getURL();
            if (status != 200 || !"https".equals(target.getProtocol())
                    || !DOWNLOAD_HOSTS.contains(target.getHost())
                    || connection.getContentLengthLong() > limit) {
                throw new IOException("Cannot retrieve update file (HTTP " + status + ")");
            }
            return connection;
        } catch (IOException | RuntimeException error) {
            connection.disconnect();
            throw error;
        }
    }

    private static byte[] smallDownload(String url, int limit) throws IOException {
        HttpsURLConnection connection = open(url, limit);
        try (InputStream input = connection.getInputStream()) {
            return readLimited(input, limit);
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] readLimited(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > limit) throw new IOException("Update metadata is too large");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
