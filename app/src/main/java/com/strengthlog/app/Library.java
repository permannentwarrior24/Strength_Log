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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class Library {
    private static final String TEMP = "strengthlog-tmp-";
    private static final String BACKUP = "strengthlog-backup-";
    private static final String SEPARATOR = "~";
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
                if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) continue;
                try {
                    String content = read(resolver, item.getValue());
                    if (Markdown.normalize(content).startsWith(Markdown.TITLE + "\n")) {
                        Training.Workout workout = Markdown.read(content);
                        scan.entries.add(new Entry(name, item.getValue(), content, workout));
                    }
                } catch (IOException | RuntimeException ex) {
                    scan.errors.put(name, ex.getMessage());
                }
            }
            scan.entries.sort(Comparator.comparing((Entry e) -> e.workout.date).reversed()
                .thenComparing(e -> e.filename));
            return scan;
        }
    }

    void save(Training.Workout workout, String text, Entry original) throws IOException {
        synchronized (Library.class) {
            for (Entry entry : scan().entries) {
                if (entry.workout.date.equals(workout.date)
                    && (original == null || !entry.filename.equals(original.filename))
                    && !(entry.filename.equals(workout.filename()) && entry.text.equals(text))) {
                    throw new IOException(workout.date + " 已有训练记录，请在历史中编辑当天记录或选择其他日期");
                }
            }
            writeWorkout(workout.filename(), text, original);
        }
    }

    // Batch import checks dates against its initial scan and each successful write.
    void saveImported(Training.Workout workout, String text) throws IOException {
        writeWorkout(workout.filename(), text, null);
    }

    private void writeWorkout(String filename, String text, Entry original) throws IOException {
        synchronized (Library.class) {
            Map<String, Uri> files = recover();
            Uri source = original == null ? null : files.get(original.filename);
            Uri destination = files.get(filename);
            if (destination != null && (source == null || filename.equals(original.filename))
                && text.equals(read(resolver, destination))) return;
            if (original != null) verify(source, original.text);
            if ((original == null || !filename.equals(original.filename)) && files.containsKey(filename)) {
                throw new IOException("目录中已存在同名记录");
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
                    String backupName = BACKUP + encodeName(original.filename)
                        + (filename.equals(original.filename) ? "" : SEPARATOR + encodeName(filename));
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
                String[] names = name.substring(BACKUP.length()).split(SEPARATOR, -1);
                if (names.length > 2) continue;
                String original = Uri.decode(names[0]);
                String target = names.length == 2 ? Uri.decode(names[1]) : original;
                if (!isMarkdownName(original) || !isMarkdownName(target)) continue;
                Uri destination = files.get(target);
                if (destination != null) {
                    try {
                        Training.Workout saved = Markdown.read(read(resolver, destination));
                        Training.Workout previous = Markdown.read(read(resolver, item.getValue()));
                        if (saved.id.equals(previous.id)) deleteQuietly(item.getValue());
                    } catch (IllegalArgumentException ignored) {
                        // Keep the backup if the destination cannot be verified.
                    }
                } else if (!files.containsKey(original)) {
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

    private static boolean isMarkdownName(String name) {
        return !name.contains("/") && !name.contains("\\") && name.toLowerCase(java.util.Locale.ROOT).endsWith(".md");
    }

    private static String encodeName(String name) {
        return name.replace("%", "%25").replace(SEPARATOR, "%7E");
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
