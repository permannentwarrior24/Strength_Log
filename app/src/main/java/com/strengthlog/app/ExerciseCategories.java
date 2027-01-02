package com.strengthlog.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class ExerciseCategories {
    static final String FILE_NAME = "exercise-categories.json";
    static final String PREF_KEY = "exercise_categories";
    static final String ALL = "全部";
    static final String UNCATEGORIZED = "未分类";
    static final List<String> BUILT_IN = Arrays.asList("胸", "背", "肩", "腿", "手臂", "核心", "全身");

    static Map<String, String> defaults(Context context) throws IOException, JSONException {
        try (InputStream input = context.getAssets().open(FILE_NAME);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return parse(new String(output.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    static Map<String, String> read(SharedPreferences prefs, String key, Map<String, String> defaults)
        throws JSONException {
        String content = prefs.getString(key, null);
        return content == null ? new TreeMap<>(defaults) : parse(content);
    }

    static Map<String, String> parse(String content) throws JSONException {
        JSONObject json = new JSONObject(content);
        Map<String, String> categories = new TreeMap<>();
        for (Iterator<String> keys = json.keys(); keys.hasNext();) {
            String name = keys.next();
            if (name.isEmpty() || !name.equals(Training.singleLine(name))
                || !(json.get(name) instanceof String category) || !validCategory(category)) {
                throw new JSONException("动作分类文件中的动作或分类格式有误");
            }
            categories.put(name, category);
        }
        return categories;
    }

    static boolean validCategory(String category) {
        return category.equals(Training.singleLine(category))
            && !category.equals(ALL) && !category.equals(UNCATEGORIZED);
    }

    static String json(Map<String, String> categories) throws JSONException {
        return new JSONObject(new TreeMap<>(categories)).toString(2) + "\n";
    }

    static Map<String, String> merge(Map<String, String> baseline, Map<String, String> local,
        Map<String, String> remote, Set<String> conflicts) {
        Map<String, String> merged = new TreeMap<>(remote);
        Set<String> names = new TreeSet<>(baseline.keySet());
        names.addAll(local.keySet());
        for (String name : names) {
            String before = baseline.get(name);
            String ours = local.get(name);
            String theirs = remote.get(name);
            if (Objects.equals(ours, before) || Objects.equals(ours, theirs)) continue;
            if (!Objects.equals(theirs, before)) {
                conflicts.add(name);
            } else if (ours == null) {
                merged.remove(name);
            } else {
                merged.put(name, ours);
            }
        }
        return merged;
    }

    static synchronized void finishSync(SharedPreferences prefs, String baselineKey,
        Map<String, String> defaults, Map<String, String> local, Map<String, String> synced)
        throws IOException, JSONException {
        Map<String, String> latest = read(prefs, PREF_KEY, defaults);
        Set<String> names = new TreeSet<>(local.keySet());
        names.addAll(synced.keySet());
        // Apply remote changes only to entries that were untouched while the request was in flight.
        for (String name : names) {
            if (!Objects.equals(latest.get(name), local.get(name))) continue;
            if (synced.containsKey(name)) latest.put(name, synced.get(name));
            else latest.remove(name);
        }
        if (!prefs.edit().putString(PREF_KEY, json(latest)).putString(baselineKey, json(synced)).commit()) {
            throw new IOException("无法保存动作分类同步进度");
        }
    }
}
