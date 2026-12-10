package com.noirfolk.listen;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class Recordings {
    private static final Uri COLLECTION = MediaStore.Audio.Media.getContentUri(
            MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final String ROOT = Environment.DIRECTORY_RECORDINGS + "/Listen/";
    private static final String NAME = MediaStore.Audio.Media.DISPLAY_NAME;
    private static final String PATH = MediaStore.Audio.Media.RELATIVE_PATH;
    private static final String MIME = MediaStore.Audio.Media.MIME_TYPE;
    private static final String PENDING = MediaStore.Audio.Media.IS_PENDING;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu/MM/dd", Locale.ROOT);
    private static final String AUDIO_MIME = "audio/mp4";
    static final ExecutorService IO = Executors.newSingleThreadExecutor();

    record Entry(Uri uri, String name, String folder, String mime, long duration) {
        String path() { return folder.substring(ROOT.length(), folder.length() - 1); }
        String date() { return path().substring(0, path().lastIndexOf('/')); }
        String app() { return path().substring(path().lastIndexOf('/') + 1); }
        String caller() { return stem(name); }
    }

    private final ContentResolver resolver;

    Recordings(Context context) {
        resolver = context.getContentResolver();
    }

    List<Entry> list() {
        List<Entry> result = new ArrayList<>();
        String[] columns = {MediaStore.Audio.Media._ID, NAME, PATH, MIME, MediaStore.Audio.Media.DURATION};
        try (Cursor cursor = resolver.query(COLLECTION, columns, PATH + " LIKE ? AND " + PENDING + " = 0",
                new String[]{ROOT + "%"}, MediaStore.Audio.Media._ID + " DESC")) {
            if (cursor == null) return result;
            while (cursor.moveToNext()) {
                String folder = cursor.getString(2);
                if (folder == null || !folder.startsWith(ROOT)
                        || !folder.substring(ROOT.length()).matches("\\d{4}/\\d{2}/\\d{2}/[^/]+/")) {
                    continue;
                }
                result.add(new Entry(ContentUris.withAppendedId(COLLECTION, cursor.getLong(0)),
                        cursor.getString(1), folder, cursor.getString(3), cursor.getLong(4)));
            }
        }
        return result;
    }

    Uri begin(LocalDate date, CallNames.Label label) throws IOException {
        return insert(DATE.format(date), label, "m4a", AUDIO_MIME);
    }

    void publish(Uri uri, LocalDate date, CallNames.Label label, boolean relabel) throws IOException {
        ContentValues values = new ContentValues();
        if (relabel) {
            try {
                update(uri, labels(DATE.format(date), label, "m4a"));
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("Listen", "Keeping the original recording labels", error);
            }
        }
        values.put(PENDING, 0);
        update(uri, values);
    }

    void rename(Entry entry, CallNames.Label label) throws IOException {
        update(entry.uri, labels(entry.date(), label, extension(entry.name)));
    }

    void discard(Uri uri) {
        if (uri != null) resolver.delete(uri, null, null);
    }

    String importTitle(Uri source) {
        return safe(stem(sourceName(source)), "Imported recording");
    }

    void importAudio(Uri source, String suggestedMime, CallNames.Label label) throws IOException {
        String name = sourceName(source);
        String mime = resolver.getType(source);
        if (!isAudioMime(mime)) mime = suggestedMime;
        if (!isAudioMime(mime)) {
            mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension(name));
        }
        if (!isAudioMime(mime)) throw new IOException("Unsupported audio format");

        String ext = extension(name);
        String extMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (!isAudioMime(extMime)) ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        if (ext == null || ext.isEmpty()) throw new IOException("Missing audio extension");

        Uri dest = insert(DATE.format(LocalDate.now()), label, ext, mime);
        boolean published = false;
        try {
            try (InputStream input = resolver.openInputStream(source);
                 OutputStream output = resolver.openOutputStream(dest)) {
                if (input == null || output == null) throw new IOException("Cannot open audio file");
                byte[] buffer = new byte[65536];
                int count = input.read(buffer);
                if (count == -1) {
                    throw new IOException("Empty audio file");
                }
                do {
                    output.write(buffer, 0, count);
                    count = input.read(buffer);
                } while (count != -1);
            }
            ContentValues values = new ContentValues();
            values.put(PENDING, 0);
            update(dest, values);
            published = true;
        } finally {
            if (!published) discard(dest);
        }
    }

    private Uri insert(String date, CallNames.Label label, String extension, String mime) throws IOException {
        ContentValues values = labels(date, label, extension);
        values.put(MIME, mime);
        values.put(PENDING, 1);
        Uri uri = resolver.insert(COLLECTION, values);
        if (uri == null) throw new IOException("Cannot create file");
        return uri;
    }

    private void update(Uri uri, ContentValues values) throws IOException {
        if (resolver.update(uri, values, null, null) != 1) {
            throw new IOException("Cannot update file");
        }
    }

    private ContentValues labels(String date, CallNames.Label label, String extension) {
        ContentValues values = new ContentValues();
        values.put(PATH, ROOT + date + "/" + safe(label.app(), "Unknown app") + "/");
        values.put(NAME, safe(label.caller(), CallNames.UNKNOWN) + "." + extension);
        return values;
    }

    private String sourceName(Uri source) {
        try (Cursor cursor = resolver.query(source, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    private static String extension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String stem(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static boolean isAudioMime(String mime) {
        return mime != null && mime.startsWith("audio/") && !mime.equals("audio/*");
    }

    static String safe(String text, String fallback) {
        String cleaned = text == null ? "" : text.replaceAll("[\\p{Cc}\\p{Cf}\\\\/:*?\"<>|]", "_")
                .strip().replaceAll("^[.]+|[.]+$", "").strip();
        if (cleaned.isEmpty()) return fallback;
        return cleaned.substring(0, cleaned.offsetByCodePoints(0,
                Math.min(60, cleaned.codePointCount(0, cleaned.length()))));
    }
}
