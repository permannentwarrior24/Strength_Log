package com.strengthlog.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class GitHubSync {
    private static final String TOMBSTONES = "github_deletions:";
    private static final String BASELINE = "github_baseline:";
    private static final int MAX_BATCH_BYTES = 2 * 1024 * 1024;
    private static final Object SYNC_LOCK = new Object();
    private static final Object DELETION_LOCK = new Object();

    static final class Config {
        final String repository;
        final String branch;
        final String folder;
        final String token;

        Config(String repository, String branch, String folder, String token) {
            this.repository = repository;
            this.branch = branch;
            this.folder = folder;
            this.token = token;
        }

        static Config load(Context context) throws Exception {
            SharedPreferences prefs = AppState.preferences(context);
            Config config = new Config(prefs.getString("github_repo", ""), prefs.getString("github_branch", ""),
                prefs.getString("github_folder", ""), Credentials.read(context));
            config.validate();
            return config;
        }

        void validate() {
            if (!repository.matches("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+")
                || repository.endsWith("/.") || repository.endsWith("/..")) {
                throw new IllegalArgumentException("仓库请填写为 所有者/仓库名");
            }
            if (!branch.isEmpty()) checkPath(branch, "分支");
            if (!folder.isEmpty()) checkPath(folder, "仓库目录");
        }

        private static void checkPath(String path, String field) {
            for (String part : path.split("/", -1)) {
                if (part.isEmpty() || ".".equals(part) || "..".equals(part) || part.contains("\\")) {
                    throw new IllegalArgumentException(field + "路径格式有误");
                }
            }
        }
    }

    static final class SyncException extends IOException {
        final int status;

        SyncException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record Remote(String sha, boolean regularFile) {}
    private record Change(String name, String content, String sha) {}

    static void recordDeletion(Context context, Uri tree, Library.Entry entry) throws Exception {
        SharedPreferences prefs = AppState.preferences(context);
        synchronized (DELETION_LOCK) {
            String repository = prefs.getString("github_repo", "");
            if (repository.isEmpty()) return;
            String key = deletionKey(tree.toString(), repository, prefs.getString("github_branch", ""),
                prefs.getString("github_folder", ""));
            JSONObject deletions = new JSONObject(prefs.getString(key, "{}"));
            deletions.put(entry.path, blobId(entry.text) + ":" + UUID.randomUUID());
            put(prefs, key, deletions.toString());
        }
    }

    static String run(Context context) throws Exception {
        synchronized (SYNC_LOCK) {
            SharedPreferences prefs = AppState.preferences(context);
            String directory = prefs.getString("directory", "");
            Config config = Config.load(context);
            if (directory.isEmpty() || config.token.isEmpty()) {
                throw new IllegalArgumentException("请先选择本地目录，并填写 GitHub 访问令牌");
            }
            GitHubSync api = new GitHubSync(config);
            JSONObject repository = api.get("");
            if (!"private".equals(repository.optString("visibility"))) {
                throw new IOException("训练记录只可同步到私有 GitHub 仓库，请更改同步设置");
            }
            String branch = config.branch.isEmpty()
                ? repository.getString("default_branch") : config.branch;
            Library library = new Library(context, Uri.parse(directory));
            Library.Scan scan = library.scan();
            String ref = "/git/ref/heads/" + encodePath(branch);
            String key = BASELINE + directory + "|" + config.repository + "|" + branch + "|" + config.folder;
            JSONObject baseline = new JSONObject(prefs.getString(key, "{}"));
            String deletionKey = deletionKey(directory, config.repository, config.branch, config.folder);

            List<Change> pending = new ArrayList<>();
            Set<String> conflicts = new HashSet<>(scan.duplicates);
            if (scan.filenames.isEmpty() && !prefs.contains(deletionKey)) return "暂无记录需要同步";

            String head = api.get(ref).getJSONObject("object").getString("sha");
            String tree = api.get("/git/commits/" + head).getJSONObject("tree").getString("sha");
            Map<String, Remote> remoteFiles = api.remoteFiles(tree);

            List<String> legacyBaseline = new ArrayList<>();
            for (Iterator<String> keys = baseline.keys(); keys.hasNext();) {
                String name = keys.next();
                if (!name.contains("/")) legacyBaseline.add(name);
            }
            for (String name : legacyBaseline) {
                String oldSha = baseline.optString(name, "");
                if (name.length() >= 5) {
                    String yearPath = name.substring(0, 4) + "/" + name;
                    Remote candidate = remoteFiles.get(yearPath);
                    if (candidate != null && candidate.regularFile && candidate.sha.equals(oldSha)) {
                        baseline.put(yearPath, oldSha);
                    }
                }
                baseline.remove(name);
            }

            for (Library.Entry entry : scan.entries) {
                if (scan.duplicates.contains(entry.filename)) continue;
                String path = entry.path;
                String local = blobId(entry.text);
                Remote remote = remoteFiles.get(path);
                String known = baseline.optString(path, "");
                if (remote != null && remote.regularFile && local.equals(remote.sha)) {
                    baseline.remove(entry.filename);
                    baseline.put(path, local);
                } else if (remote == null ? known.isEmpty() : remote.regularFile && remote.sha.equals(known)) {
                    pending.add(new Change(path, entry.text, local));
                } else {
                    conflicts.add(path);
                }
            }

            JSONObject deletions;
            synchronized (DELETION_LOCK) {
                deletions = new JSONObject(prefs.getString(deletionKey, "{}"));
            }
            Set<String> completedDeletions = new HashSet<>();
            for (Iterator<String> keys = deletions.keys(); keys.hasNext();) {
                String name = keys.next();
                if (scan.paths.contains(name) || (!name.contains("/") && scan.filenames.contains(name))) continue;
                Remote remote = remoteFiles.get(name);
                String known = baseline.optString(name, "");
                if (remote == null) {
                    baseline.remove(name);
                    completedDeletions.add(name);
                } else if (remote.regularFile && (remote.sha.equals(known)
                    || deletions.getString(name).startsWith(remote.sha + ":"))) {
                    pending.add(new Change(name, null, null));
                } else {
                    conflicts.add(name);
                }
            }

            put(prefs, key, baseline.toString());
            int count = 0;
            while (count < pending.size()) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("同步已暂停");
                JSONArray changes = new JSONArray();
                int end = count;
                int bytes = 0;
                while (end < pending.size()) {
                    Change change = pending.get(end);
                    int size = change.content == null ? 0 : change.content.getBytes(StandardCharsets.UTF_8).length;
                    if (end > count && (bytes + size > MAX_BATCH_BYTES || end - count >= 200)) break;
                    JSONObject item = new JSONObject().put("path", api.filePath(change.name))
                        .put("mode", "100644").put("type", "blob");
                    if (change.content == null) item.put("sha", JSONObject.NULL);
                    else item.put("content", change.content);
                    changes.put(item);
                    bytes += size;
                    end++;
                }
                tree = api.call("POST", "/git/trees",
                    new JSONObject().put("base_tree", tree).put("tree", changes)).getString("sha");
                String commit = api.call("POST", "/git/commits", new JSONObject()
                    .put("message", "同步 Strength Log 训练记录")
                    .put("tree", tree).put("parents", new JSONArray().put(head))).getString("sha");
                if (Thread.currentThread().isInterrupted()) throw new IOException("同步已暂停");
                if (!directory.equals(prefs.getString("directory", ""))
                    || !config.repository.equals(prefs.getString("github_repo", ""))
                    || !config.branch.equals(prefs.getString("github_branch", ""))
                    || !config.folder.equals(prefs.getString("github_folder", ""))) {
                    throw new IllegalArgumentException("同步设置已变更，请重新同步");
                }
                api.call("PATCH", "/git/refs/heads/" + encodePath(branch),
                    new JSONObject().put("sha", commit).put("force", false));
                head = commit;
                for (; count < end; count++) {
                    Change change = pending.get(count);
                    if (change.sha == null) {
                        baseline.remove(change.name);
                        completedDeletions.add(change.name);
                    } else baseline.put(change.name, change.sha);
                }
                put(prefs, key, baseline.toString());
            }
            clearDeletions(prefs, deletionKey, deletions, completedDeletions);

            String result = count == 0 ? "已是最新" : "已同步 " + count + " 个文件";
            if (!conflicts.isEmpty()) {
                result += "。有 " + conflicts.size() + " 个同名文件或远端改动待处理：" + conflicts.iterator().next();
            }
            if (!scan.errors.isEmpty()) result += "。跳过 " + scan.errors.size() + " 个无法读取的文件";
            return result;
        }
    }

    private final Config config;

    private GitHubSync(Config config) {
        this.config = config;
    }

    private String filePath(String filename) {
        return config.folder.isEmpty() ? filename : config.folder + "/" + filename;
    }

    private Map<String, Remote> remoteFiles(String rootTree) throws Exception {
        String sha = rootTree;
        if (!config.folder.isEmpty()) {
            JSONArray items = readTree(sha);
            for (String part : config.folder.split("/")) {
                JSONObject child = null;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    if (part.equals(item.getString("path"))) {
                        child = item;
                        break;
                    }
                }
                if (child == null) return new HashMap<>();
                if (!"tree".equals(child.getString("type"))) {
                    throw new IOException("GitHub 仓库目录与已有文件重名");
                }
                sha = child.getString("sha");
                items = readTree(sha);
            }
        }
        JSONObject tree = get("/git/trees/" + sha + "?recursive=1");
        if (tree.optBoolean("truncated")) throw new IOException("GitHub 目录条目过多，请选择较小的仓库目录");
        JSONArray items = tree.getJSONArray("tree");
        Map<String, Remote> files = new LinkedHashMap<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (!"blob".equals(item.getString("type"))) continue;
            boolean file = "100644".equals(item.getString("mode")) || "100755".equals(item.getString("mode"));
            files.put(item.getString("path"), new Remote(item.getString("sha"), file));
        }
        return files;
    }

    private JSONArray readTree(String sha) throws Exception {
        JSONObject tree = get("/git/trees/" + sha);
        if (tree.optBoolean("truncated")) throw new IOException("GitHub 目录条目过多，请选择较小的仓库目录");
        return tree.getJSONArray("tree");
    }

    private JSONObject get(String path) throws Exception {
        return call("GET", path, null);
    }

    private JSONObject call(String method, String path, JSONObject body) throws Exception {
        URL url = new URL("https://api.github.com/repos/" + config.repository + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(20000);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("Authorization", "Bearer " + config.token);
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        connection.setRequestProperty("User-Agent", "Strength-Log-Android");
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            if (status >= 200 && status < 300) {
                try (InputStream in = connection.getInputStream();
                     ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int length;
                    while ((length = in.read(buffer)) != -1) out.write(buffer, 0, length);
                    return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                }
            }
            String error = switch (status) {
                case 401, 403 -> "请检查令牌、仓库授权和分支写入权限";
                case 404, 409 -> "请检查仓库和分支，并确认仓库已有一次提交";
                case 422 -> "分支可能已变更，或 GitHub 拒绝更新。请刷新后重试";
                default -> "GitHub 暂时无法完成请求";
            };
            throw new SyncException(status, error + "（HTTP " + status + "）");
        } finally {
            connection.disconnect();
        }
    }

    private static void put(SharedPreferences prefs, String key, String value) throws IOException {
        if (!prefs.edit().putString(key, value).commit()) throw new IOException("无法保存同步进度");
    }

    private static String deletionKey(String directory, String repository, String branch, String folder) {
        return TOMBSTONES + directory + "|" + repository + "|" + branch + "|" + folder;
    }

    private static void clearDeletions(SharedPreferences prefs, String key, JSONObject captured,
        Set<String> completed) throws Exception {
        if (completed.isEmpty()) return;
        synchronized (DELETION_LOCK) {
            JSONObject current = new JSONObject(prefs.getString(key, "{}"));
            for (String name : completed) {
                if (captured.getString(name).equals(current.optString(name))) current.remove(name);
            }
            if (current.length() == 0) {
                if (!prefs.edit().remove(key).commit()) throw new IOException("无法保存同步进度");
            } else put(prefs, key, current.toString());
        }
    }

    private static String encodePath(String path) {
        String[] segments = path.split("/");
        for (int i = 0; i < segments.length; i++) segments[i] = Uri.encode(segments[i]);
        return String.join("/", segments);
    }

    private static String blobId(String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        byte[] hash = digest.digest(bytes);
        StringBuilder hex = new StringBuilder(40);
        for (byte value : hash) {
            int number = value & 0xFF;
            hex.append(Character.forDigit(number >>> 4, 16)).append(Character.forDigit(number & 15, 16));
        }
        return hex.toString();
    }
}
