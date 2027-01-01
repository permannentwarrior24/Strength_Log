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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

final class Library {
    private static final String TEMP = "strengthlog-tmp-";
    private static final String BACKUP = "strengthlog-backup-";
    private static final String SEPARATOR = "~";
    private static final Pattern DATE_FILENAME = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.md");
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final ContentResolver resolver;
    private final Uri tree;
    private final Folder root;

    private record Folder(Uri uri, String path) {}
    private record Document(String name, Uri uri, boolean directory) {}
    private record LocalFile(Folder folder, String name, Uri uri) {
        String path() {
            return folder.path + name;
        }
    }

    private static final class FileIndex {
        final Map<String, List<LocalFile>> records = new HashMap<>();
        final List<LocalFile> backups = new ArrayList<>();
        final List<LocalFile> temporary = new ArrayList<>();

        void add(LocalFile file) {
            records.computeIfAbsent(file.name, key -> new ArrayList<>()).add(file);
        }

        LocalFile find(String name, String path) throws IOException {
            LocalFile match = null;
            for (LocalFile file : records.getOrDefault(name, Collections.emptyList())) {
                if (path != null && !path.equals(file.path())) continue;
                if (match != null) throw new IOException("存在多份同日记录，请从历史重新打开要编辑的文件");
                match = file;
            }
            return match;
        }
    }

    static final class Entry {
        final String filename;
        final String path;
        final String text;
        final Training.Workout workout;

        Entry(String filename, String path, String text, Training.Workout workout) {
            this.filename = filename;
            this.path = path;
            this.text = text;
            this.workout = workout;
        }
    }

    static final class Scan {
        final List<Entry> entries = new ArrayList<>();
        final Set<String> filenames = new HashSet<>();
        final Set<String> paths = new HashSet<>();
        final Set<String> duplicates = new HashSet<>();
        final Map<String, String> errors = new LinkedHashMap<>();
    }

    Library(Context context, Uri tree) {
        resolver = context.getContentResolver();
        this.tree = tree;
        root = new Folder(DocumentsContract.buildDocumentUriUsingTree(tree,
            DocumentsContract.getTreeDocumentId(tree)), "");
    }

    String title() {
        return displayName(resolver, root.uri);
    }

    Scan scan() throws IOException {
        synchronized (Library.class) {
            FileIndex files = recover();
            Scan scan = new Scan();
            scan.filenames.addAll(files.records.keySet());
            for (Map.Entry<String, List<LocalFile>> item : files.records.entrySet()) {
                String name = item.getKey();
                if (item.getValue().size() > 1) scan.duplicates.add(name);
                for (LocalFile file : item.getValue()) {
                    scan.paths.add(file.path());
                    try {
                        String content = read(resolver, file.uri);
                        Training.Workout workout = Markdown.read(content);
                        if (!name.equals(workout.filename())) throw new IOException("文件名与训练日期不一致");
                        scan.entries.add(new Entry(name, file.path(), content, workout));
                    } catch (IOException | RuntimeException ex) {
                        scan.errors.put(file.path(), ex.getMessage() == null ? "无法读取文件" : ex.getMessage());
                    }
                }
            }
            scan.entries.sort(Comparator.comparing((Entry e) -> e.workout.date).reversed()
                .thenComparing(e -> e.path));
            return scan;
        }
    }

    void save(Training.Workout workout, String text, Entry original) throws IOException {
        String filename = workout.filename();
        if (!DATE_FILENAME.matcher(filename).matches()) throw new IOException("训练日期须为 YYYY-MM-DD 格式");
        synchronized (Library.class) {
            FileIndex files = recover();
            boolean sameDate = original != null && filename.equals(original.filename);
            LocalFile source = original == null ? null : files.find(original.filename, original.path);
            String year = filename.substring(0, 4);
            List<LocalFile> destinations = files.records.getOrDefault(filename, Collections.emptyList());
            if (sameDate && source != null && text.equals(read(resolver, source.uri))) return;
            if (!sameDate && source == null && destinations.size() == 1) {
                LocalFile destination = destinations.get(0);
                if ((original == null || destination.path().equals(year + "/" + filename))
                    && text.equals(read(resolver, destination.uri))) return;
            }
            if (original != null) verify(source == null ? null : source.uri, original.text);
            if (!sameDate && !destinations.isEmpty()) {
                throw new IOException(workout.date + " 已有训练记录，请在历史中编辑当天记录或选择其他日期");
            }

            Folder destination = sameDate ? source.folder : yearFolder(year);
            Uri temp = DocumentsContract.createDocument(resolver, destination.uri, "application/octet-stream",
                TEMP + UUID.randomUUID());
            if (temp == null) throw new IOException("无法创建临时文件");
            Uri backup = null;
            try {
                write(temp, text);
                verify(temp, text);
                if (source != null) {
                    verify(source.uri, original.text);
                    String backupName = BACKUP + original.filename + SEPARATOR + filename
                        + SEPARATOR + fingerprint(text);
                    if (!sameDate) backupName += SEPARATOR + year;
                    backup = rename(source.uri, backupName);
                    verify(backup, original.text);
                }
                if (hasName(destination, filename) || (!sameDate && files().records.containsKey(filename))) {
                    throw new IOException("同名文件刚刚被创建");
                }
                temp = rename(temp, filename);
                if (!filename.equals(displayName(resolver, temp))) {
                    throw new IOException("文件提供方未保留指定的 Markdown 文件名");
                }
                if (backup != null) deleteQuietly(backup);
            } catch (IOException | RuntimeException ex) {
                if (temp != null) deleteQuietly(temp);
                if (backup != null) {
                    try {
                        if (!hasName(source.folder, original.filename)) {
                            rename(backup, original.filename);
                        }
                    } catch (IOException | RuntimeException rollback) {
                        ex.addSuppressed(rollback);
                    }
                }
                throw ex;
            }
        }
    }

    void delete(Entry entry) throws IOException {
        synchronized (Library.class) {
            LocalFile current = recover().find(entry.filename, entry.path);
            verify(current == null ? null : current.uri, entry.text);
            if (!DocumentsContract.deleteDocument(resolver, current.uri)) throw new IOException("无法删除本地文件");
        }
    }

    private FileIndex recover() throws IOException {
        FileIndex files = files();
        for (LocalFile temp : files.temporary) {
            try {
                UUID.fromString(temp.name.substring(TEMP.length()));
                deleteQuietly(temp.uri);
            } catch (IllegalArgumentException ignored) {
                // Only remove temporary files with the application's naming convention.
            }
        }
        for (LocalFile backup : files.backups) {
            String[] parts = backup.name.substring(BACKUP.length()).split(SEPARATOR, -1);
            if ((parts.length != 3 && parts.length != 4) || !DATE_FILENAME.matcher(parts[0]).matches()
                || !DATE_FILENAME.matcher(parts[1]).matches()) continue;
            String targetFolder = backup.folder.path;
            if (parts.length == 4) {
                if (!parts[3].equals(parts[1].substring(0, 4))) continue;
                targetFolder = parts[3] + "/";
            }
            LocalFile destination = files.find(parts[1], targetFolder + parts[1]);
            if (destination != null) {
                try {
                    if (fingerprint(read(resolver, destination.uri)).equals(parts[2])) {
                        deleteQuietly(backup.uri);
                        continue;
                    }
                } catch (IOException ignored) {
                    // Keep the backup if the destination cannot be verified.
                }
            }
            if (!hasName(backup.folder, parts[0])) {
                files.add(new LocalFile(backup.folder, parts[0], rename(backup.uri, parts[0])));
            }
        }
        return files;
    }

    private FileIndex files() throws IOException {
        FileIndex result = new FileIndex();
        ArrayDeque<Folder> pending = new ArrayDeque<>();
        Set<Uri> visited = new HashSet<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            Folder folder = pending.removeFirst();
            if (!visited.add(folder.uri)) continue;
            for (Document child : children(folder)) {
                if (child.directory) {
                    pending.addLast(new Folder(child.uri, folder.path + child.name + "/"));
                    continue;
                }
                LocalFile file = new LocalFile(folder, child.name, child.uri);
                if (DATE_FILENAME.matcher(child.name).matches()) result.add(file);
                else if (child.name.startsWith(BACKUP)) result.backups.add(file);
                else if (child.name.startsWith(TEMP)) result.temporary.add(file);
            }
        }
        return result;
    }

    private List<Document> children(Folder folder) throws IOException {
        List<Document> result = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
            DocumentsContract.getDocumentId(folder.uri));
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
            if (cursor == null) throw new IOException("无法读取目录：" + folder.path);
            while (cursor.moveToNext()) {
                Uri item = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                result.add(new Document(cursor.getString(1), item,
                    DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))));
            }
        }
        return result;
    }

    private Folder yearFolder(String year) throws IOException {
        Document found = null;
        for (Document child : children(root)) {
            if (!year.equals(child.name)) continue;
            if (!child.directory || found != null) throw new IOException("年份目录存在重名项目：" + year);
            found = child;
        }
        if (found != null) return new Folder(found.uri, year + "/");
        Uri uri = DocumentsContract.createDocument(resolver, root.uri, DocumentsContract.Document.MIME_TYPE_DIR, year);
        if (uri == null || !year.equals(displayName(resolver, uri))) throw new IOException("无法创建年份目录：" + year);
        return new Folder(uri, year + "/");
    }

    private boolean hasName(Folder folder, String name) throws IOException {
        return children(folder).stream().anyMatch(child -> name.equals(child.name));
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
