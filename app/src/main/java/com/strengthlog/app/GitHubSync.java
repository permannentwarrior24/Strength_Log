package com.strengthlog.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;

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
import java.util.TreeSet;
import java.util.UUID;

final class GitHubSync {
    private static final String TOMBSTONES = "github_deletions:";
    private static final String BASELINE = "github_baseline:";
    private static final String CATEGORY_BASELINE = "github_category_baseline:";
    private static final String ORDER_BASELINE = "github_order_baseline:";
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
    private record CategorySync(String baselineKey, Map<String, String> defaults,
        Map<String, String> local, Map<String, String> merged, Change upload, String issue) {
        void finish(SharedPreferences prefs) throws Exception {
            ExerciseCategories.finishSync(prefs, baselineKey, defaults, local, merged);
        }
    }
    private record OrderSync(String baselineKey, Map<String, List<String>> local,
        Map<String, List<String>> merged, Change upload, String issue) {
        void finish(SharedPreferences prefs) throws Exception {
            ExerciseOrder.finishSync(prefs, baselineKey, local, merged);
        }
    }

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
            if (config.token.isEmpty()) {
                throw new IllegalArgumentException("请先填写 GitHub 访问令牌");
            }
            GitHubSync api = new GitHubSync(config);
            JSONObject repository = api.get("");
            if (!"private".equals(repository.optString("visibility"))) {
                throw new IOException("训练记录只可同步到私有 GitHub 仓库，请更改同步设置");
            }
            String branch = config.branch.isEmpty()
                ? repository.getString("default_branch") : config.branch;
            Library.Scan scan = directory.isEmpty() ? new Library.Scan()
                : new Library(context, Uri.parse(directory)).scan();
            String ref = "/git/ref/heads/" + encodePath(branch);
            String key = BASELINE + directory + "|" + config.repository + "|" + branch + "|" + config.folder;
            JSONObject baseline = new JSONObject(prefs.getString(key, "{}"));
            String deletionKey = deletionKey(directory, config.repository, config.branch, config.folder);

            List<Change> pending = new ArrayList<>();
            Set<String> conflicts = new HashSet<>(scan.duplicates);
            String head = api.get(ref).getJSONObject("object").getString("sha");
            String tree = api.get("/git/commits/" + head).getJSONObject("tree").getString("sha");
            Map<String, Remote> remoteFiles = api.remoteFiles(tree);
            CategorySync categories = api.planCategories(context, prefs, branch,
                remoteFiles.get(ExerciseCategories.FILE_NAME));
            if (categories.upload != null) {
                pending.add(categories.upload);
            } else if (categories.issue.isEmpty()) {
                checkTarget(prefs, directory, config);
                categories.finish(prefs);
            }
            OrderSync order = api.planOrder(prefs, branch, remoteFiles.get(ExerciseOrder.FILE_NAME));
            if (order.upload != null) {
                pending.add(order.upload);
            } else if (order.issue.isEmpty()) {
                checkTarget(prefs, directory, config);
                order.finish(prefs);
            }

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
                String message = "同步 Strength Log 训练记录";
                String first = pending.get(count).name;
                if (first.equals(ExerciseCategories.FILE_NAME) || first.equals(ExerciseOrder.FILE_NAME)) {
                    message = "同步 Strength Log 动作设置";
                    if (!pending.get(end - 1).name.endsWith(".json")) message += "和训练记录";
                }
                String commit = api.call("POST", "/git/commits", new JSONObject()
                    .put("message", message)
                    .put("tree", tree).put("parents", new JSONArray().put(head))).getString("sha");
                checkTarget(prefs, directory, config);
                api.call("PATCH", "/git/refs/heads/" + encodePath(branch),
                    new JSONObject().put("sha", commit).put("force", false));
                head = commit;
                for (; count < end; count++) {
                    Change change = pending.get(count);
                    if (change.name.equals(ExerciseCategories.FILE_NAME)) {
                        categories.finish(prefs);
                    } else if (change.name.equals(ExerciseOrder.FILE_NAME)) {
                        order.finish(prefs);
                    } else if (change.sha == null) {
                        baseline.remove(change.name);
                        completedDeletions.add(change.name);
                    } else baseline.put(change.name, change.sha);
                }
                put(prefs, key, baseline.toString());
            }
            clearDeletions(prefs, deletionKey, deletions, completedDeletions);

            String result = "已是最新";
            if (count > 0) result = "已同步 " + count + " 个文件";
            else if (!categories.issue.isEmpty() || !order.issue.isEmpty() || !conflicts.isEmpty()) result = "同步检查完成";
            if (!conflicts.isEmpty()) {
                result += "。有 " + conflicts.size() + " 个同名文件或远端改动待处理：" + conflicts.iterator().next();
            }
            if (!scan.errors.isEmpty()) result += "。跳过 " + scan.errors.size() + " 个无法读取的文件";
            if (!categories.issue.isEmpty()) result += "。" + categories.issue;
            else if (!categories.local.equals(categories.merged)) result += "。已更新本地动作分类";
            if (!order.issue.isEmpty()) result += "。" + order.issue;
            else if (!order.local.equals(order.merged)) result += "。已更新本地动作顺序";
            return result;
        }
    }

    private final Config config;

    private GitHubSync(Config config) {
        this.config = config;
    }

    private CategorySync planCategories(Context context, SharedPreferences prefs, String branch,
        Remote remote) throws Exception {
        String key = CATEGORY_BASELINE + config.repository + "|" + branch + "|" + config.folder;
        Map<String, String> defaults = ExerciseCategories.defaults(context);
        Map<String, String> local = ExerciseCategories.read(prefs, ExerciseCategories.PREF_KEY, defaults);
        String content = ExerciseCategories.json(local);
        String sha = blobId(content);
        if (remote == null) {
            return new CategorySync(key, defaults, local, local,
                new Change(ExerciseCategories.FILE_NAME, content, sha), "");
        }
        if (!remote.regularFile) {
            return new CategorySync(key, defaults, local, null, null,
                "GitHub 上的 " + ExerciseCategories.FILE_NAME + " 与已有目录或特殊文件重名");
        }
        if (sha.equals(remote.sha)) return new CategorySync(key, defaults, local, local, null, "");

        Map<String, String> baseline = ExerciseCategories.read(prefs, key, defaults);
        Map<String, String> remoteCategories;
        try {
            remoteCategories = ExerciseCategories.parse(readBlob(remote));
        } catch (IllegalArgumentException | org.json.JSONException ex) {
            return new CategorySync(key, defaults, local, null, null,
                "GitHub 上的动作分类文件格式有误");
        }

        Set<String> conflicts = new TreeSet<>();
        Map<String, String> merged = ExerciseCategories.merge(baseline, local, remoteCategories, conflicts);
        if (!conflicts.isEmpty()) {
            return new CategorySync(key, defaults, local, null, null,
                "动作分类冲突（" + conflicts.size() + " 项）：" + conflicts.iterator().next());
        }
        Change upload = null;
        if (!merged.equals(remoteCategories)) {
            content = ExerciseCategories.json(merged);
            upload = new Change(ExerciseCategories.FILE_NAME, content, blobId(content));
        }
        return new CategorySync(key, defaults, local, merged, upload, "");
    }

    private OrderSync planOrder(SharedPreferences prefs, String branch, Remote remote) throws Exception {
        String key = ORDER_BASELINE + config.repository + "|" + branch + "|" + config.folder;
        Map<String, List<String>> local = ExerciseOrder.read(prefs);
        String content = ExerciseOrder.json(local);
        String sha = blobId(content);
        if (remote == null) {
            Change upload = local.isEmpty() ? null : new Change(ExerciseOrder.FILE_NAME, content, sha);
            return new OrderSync(key, local, local, upload, "");
        }
        if (!remote.regularFile) {
            return new OrderSync(key, local, null, null,
                "GitHub 上的 " + ExerciseOrder.FILE_NAME + " 与已有目录或特殊文件重名");
        }
        if (sha.equals(remote.sha)) return new OrderSync(key, local, local, null, "");

        Map<String, List<String>> remoteOrder;
        try {
            remoteOrder = ExerciseOrder.parse(readBlob(remote));
        } catch (IllegalArgumentException | org.json.JSONException ex) {
            return new OrderSync(key, local, null, null, "GitHub 上的动作顺序文件格式有误");
        }
        Map<String, List<String>> baseline = ExerciseOrder.parse(prefs.getString(key, "{}"));
        Set<String> conflicts = new TreeSet<>();
        Map<String, List<String>> merged = ExerciseCategories.merge(baseline, local, remoteOrder, conflicts);
        if (!conflicts.isEmpty()) {
            String category = conflicts.iterator().next();
            if (category.isEmpty()) category = ExerciseCategories.UNCATEGORIZED;
            return new OrderSync(key, local, null, null,
                "动作顺序冲突（" + conflicts.size() + " 个分类）：" + category);
        }
        Change upload = null;
        if (!merged.equals(remoteOrder)) {
            content = ExerciseOrder.json(merged);
            upload = new Change(ExerciseOrder.FILE_NAME, content, blobId(content));
        }
        return new OrderSync(key, local, merged, upload, "");
    }

    private String readBlob(Remote remote) throws Exception {
        JSONObject blob = get("/git/blobs/" + remote.sha);
        if (!"base64".equals(blob.optString("encoding"))) throw new IllegalArgumentException("不支持的文件编码");
        return new String(Base64.decode(blob.getString("content"), Base64.DEFAULT), StandardCharsets.UTF_8);
    }

    private static void checkTarget(SharedPreferences prefs, String directory, Config config) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("同步已暂停");
        if (!directory.equals(prefs.getString("directory", ""))
            || !config.repository.equals(prefs.getString("github_repo", ""))
            || !config.branch.equals(prefs.getString("github_branch", ""))
            || !config.folder.equals(prefs.getString("github_folder", ""))) {
            throw new IllegalArgumentException("同步设置已变更，请重新同步");
        }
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
            String path = item.getString("path");
            boolean blob = "blob".equals(item.getString("type"));
            if (!blob && !ExerciseCategories.FILE_NAME.equals(path) && !ExerciseOrder.FILE_NAME.equals(path)) continue;
            boolean file = blob && ("100644".equals(item.getString("mode")) || "100755".equals(item.getString("mode")));
            files.put(path, new Remote(item.getString("sha"), file));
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
