package com.strengthlog.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

final class Library {
    private static final String TEMP = "strengthlog-tmp-";
    private static final String BACKUP = "strengthlog-backup-";
    private static final String SEPARATOR = "~";
    private static final Pattern DATE_FILENAME = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.md");
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final ContentResolver resolver;
    final Uri tree;
    private final Uri root;

    static final class Entry {
        final String filename;
        final Uri uri;
        final String text;
        final Training.Workout workout;

        Entry(String filename, Uri uri, String text, Training.Workout workout) {
            this.filename = filename;
            this.uri = uri;
            this.text = text;
            this.workout = workout;
        }
    }

    static final class Scan {
        final List<Entry> entries = new ArrayList<>();
        final java.util.Set<String> filenames = new java.util.HashSet<>();
        final Map<String, String> errors = new LinkedHashMap<>();
    }

    Library(Context context, Uri tree) {
        resolver = context.getContentResolver();
        this.tree = tree;
        root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    String title() {
        return displayName(resolver, root);
    }

    Scan scan() throws IOException {
        synchronized (Library.class) {
            Map<String, Uri> files = recover();
            Scan scan = new Scan();
            scan.filenames.addAll(files.keySet());
            for (Map.Entry<String, Uri> item : files.entrySet()) {
                String name = item.getKey();
                if (!DATE_FILENAME.matcher(name).matches()) continue;
                try {
                    String content = read(resolver, item.getValue());
                    Training.Workout workout = Markdown.read(content);
                    if (!name.equals(workout.filename())) throw new IOException("文件名与训练日期不一致");
                    scan.entries.add(new Entry(name, item.getValue(), content, workout));
                } catch (IOException | RuntimeException ex) {
                    scan.errors.put(name, ex.getMessage());
                }
            }
            scan.entries.sort(Comparator.comparing((Entry e) -> e.workout.date).reversed());
            return scan;
        }
    }

    void save(Training.Workout workout, String text, Entry original) throws IOException {
        String filename = workout.filename();
        if (!DATE_FILENAME.matcher(filename).matches()) throw new IOException("训练日期须为 YYYY-MM-DD 格式");
        synchronized (Library.class) {
            Map<String, Uri> files = recover();
            Uri source = original == null ? null : files.get(original.filename);
            Uri destination = files.get(filename);
            if (destination != null && (source == null || filename.equals(original.filename))
                && text.equals(read(resolver, destination))) return;
            if (original != null) verify(source, original.text);
            if ((original == null || !filename.equals(original.filename)) && files.containsKey(filename)) {
                throw new IOException(workout.date + " 已有训练记录，请在历史中编辑当天记录或选择其他日期");
            }

            Uri temp = DocumentsContract.createDocument(resolver, root, "application/octet-stream",
                TEMP + UUID.randomUUID());
            if (temp == null) throw new IOException("无法创建临时文件");
            Uri backup = null;
            try {
                write(temp, text);
                verify(temp, text);
                if (source != null) {
                    verify(source, original.text);
                    String backupName = BACKUP + original.filename + SEPARATOR + filename
                        + SEPARATOR + fingerprint(text);
                    backup = rename(source, backupName);
                    verify(backup, original.text);
                }
                if (files().containsKey(filename)) throw new IOException("同名文件刚刚被创建");
                Uri saved = rename(temp, filename);
                String actual = displayName(resolver, saved);
                if (!actual.equals(filename)) {
                    temp = saved;
                    throw new IOException("文件提供方未保留指定的 Markdown 文件名");
                }
                temp = null;
                if (backup != null) deleteQuietly(backup);
            } catch (IOException | RuntimeException ex) {
                if (backup != null && !files().containsKey(original.filename)) {
                    try {
                        rename(backup, original.filename);
                    } catch (IOException | RuntimeException rollback) {
                        ex.addSuppressed(rollback);
                    }
                }
                throw ex;
            } finally {
                if (temp != null) deleteQuietly(temp);
            }
        }
    }

    void delete(Entry entry) throws IOException {
        synchronized (Library.class) {
            Uri current = recover().get(entry.filename);
            verify(current, entry.text);
            if (!DocumentsContract.deleteDocument(resolver, current)) throw new IOException("无法删除本地文件");
        }
    }

    private Map<String, Uri> recover() throws IOException {
        Map<String, Uri> files = files();
        for (Map.Entry<String, Uri> item : new ArrayList<>(files.entrySet())) {
            String name = item.getKey();
            if (name.startsWith(TEMP)) {
                try {
                    UUID.fromString(name.substring(TEMP.length()));
                    deleteQuietly(item.getValue());
                } catch (IllegalArgumentException ignored) {
                    // Only remove temporary files with the application's naming convention.
                }
            } else if (name.startsWith(BACKUP)) {
                String[] parts = name.substring(BACKUP.length()).split(SEPARATOR, -1);
                if (parts.length != 3 || !DATE_FILENAME.matcher(parts[0]).matches()
                    || !DATE_FILENAME.matcher(parts[1]).matches()) continue;
                String original = parts[0];
                String target = parts[1];
                Uri destination = files.get(target);
                if (destination != null) {
                    try {
                        if (fingerprint(read(resolver, destination)).equals(parts[2])) {
                            deleteQuietly(item.getValue());
                            files.remove(name);
                            continue;
                        }
                    } catch (IOException ignored) {
                        // Keep the backup if the destination cannot be verified.
                    }
                }
                if (!files.containsKey(original)) {
                    files.put(original, rename(item.getValue(), original));
                }
                files.remove(name);
            }
        }
        return files;
    }

    private Map<String, Uri> files() throws IOException {
        Map<String, Uri> result = new HashMap<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(root));
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
            if (cursor == null) throw new IOException("无法读取保存目录");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (!DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                    Uri item = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                    if (result.put(name, item) != null) throw new IOException("目录中存在重名文件：" + name);
                }
            }
        }
        return result;
    }

    private void verify(Uri uri, String expected) throws IOException {
        if (uri == null || !expected.equals(read(resolver, uri))) {
            throw new IOException("文件已在外部修改或移动，请重新打开后再编辑");
        }
    }

    private static String fingerprint(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    private Uri rename(Uri uri, String name) throws IOException {
        Uri renamed = DocumentsContract.renameDocument(resolver, uri, name);
        if (renamed == null) throw new IOException("此目录无法安全重命名文件");
        return renamed;
    }

    private void deleteQuietly(Uri uri) {
        try {
            DocumentsContract.deleteDocument(resolver, uri);
        } catch (IOException | RuntimeException ignored) {
            // A subsequent directory scan can finish cleanup.
        }
    }

    private void write(Uri uri, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("单条记录超过 2 MB");
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "wt");
        if (descriptor == null) throw new IOException("无法打开临时文件");
        try (FileOutputStream stream = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
            stream.write(bytes);
            stream.flush();
            stream.getFD().sync();
        }
    }

    static String read(ContentResolver resolver, Uri uri) throws IOException {
        try (InputStream stream = resolver.openInputStream(uri);
             ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            if (stream == null) throw new IOException("无法打开文件");
            byte[] buffer = new byte[8192];
            int length;
            while ((length = stream.read(buffer)) != -1) {
                if (result.size() + length > MAX_BYTES) throw new IOException("文件超过 2 MB");
                result.write(buffer, 0, length);
            }
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(result.toByteArray())).toString();
        }
    }

    static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        }
        return "已选目录";
    }
}
