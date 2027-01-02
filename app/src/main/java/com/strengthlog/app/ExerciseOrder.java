package com.strengthlog.app;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class ExerciseOrder {
    static final String FILE_NAME = "exercise-order.json";
    static final String PREF_PREFIX = "exercise_order:";

    static List<String> read(SharedPreferences prefs, String category) {
        return readLocal(prefs.getString(PREF_PREFIX + category, "[]"));
    }

    static Map<String, List<String>> read(SharedPreferences prefs) {
        Map<String, List<String>> order = new TreeMap<>();
        prefs.getAll().forEach((key, value) -> {
            if (!key.startsWith(PREF_PREFIX) || !(value instanceof String saved)) return;
            String category = key.substring(PREF_PREFIX.length());
            List<String> names = readLocal(saved);
            if (ExerciseCategories.validCategory(category) && !names.isEmpty()) order.put(category, names);
        });
        return order;
    }

    private static List<String> readLocal(String saved) {
        try {
            return readNames(new JSONArray(saved));
        } catch (JSONException ex) {
            return Collections.emptyList();
        }
    }

    private static List<String> readNames(JSONArray items) throws JSONException {
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < items.length(); i++) {
            if (!(items.get(i) instanceof String name) || name.trim().isEmpty()
                || name.indexOf('\n') >= 0 || name.indexOf('\r') >= 0 || !names.add(name)) {
                throw new JSONException("动作顺序中的名称格式有误或重复");
            }
        }
        return new ArrayList<>(names);
    }

    static Map<String, List<String>> parse(String content) throws JSONException {
        JSONObject json = new JSONObject(content);
        Map<String, List<String>> order = new TreeMap<>();
        for (Iterator<String> keys = json.keys(); keys.hasNext();) {
            String category = keys.next();
            if (!ExerciseCategories.validCategory(category)) throw new JSONException("动作分类名称格式有误");
            List<String> names = readNames(json.getJSONArray(category));
            if (!names.isEmpty()) order.put(category, names);
        }
        return order;
    }

    static String json(Map<String, List<String>> order) throws JSONException {
        JSONObject json = new JSONObject();
        for (Map.Entry<String, List<String>> entry : order.entrySet()) {
            json.put(entry.getKey(), new JSONArray(entry.getValue()));
        }
        return json.toString(2) + "\n";
    }

    static void put(SharedPreferences.Editor edit, String category, List<String> names) {
        String key = PREF_PREFIX + category;
        if (names == null || names.isEmpty()) edit.remove(key);
        else edit.putString(key, new JSONArray(names).toString());
    }

    static synchronized void save(SharedPreferences prefs, String category, List<String> names) throws IOException {
        Set<String> fullOrder = new LinkedHashSet<>(read(prefs, category));
        fullOrder.addAll(names);
        Set<String> visible = new HashSet<>(names);
        Iterator<String> reordered = names.iterator();
        List<String> saved = new ArrayList<>();
        for (String name : fullOrder) saved.add(visible.contains(name) ? reordered.next() : name);
        SharedPreferences.Editor edit = prefs.edit();
        put(edit, category, saved);
        if (!edit.commit()) throw new IOException("无法保存动作顺序");
    }

    static synchronized void finishSync(SharedPreferences prefs, String baselineKey,
        Map<String, List<String>> local, Map<String, List<String>> synced) throws IOException, JSONException {
        Map<String, List<String>> latest = read(prefs);
        SharedPreferences.Editor edit = prefs.edit().putString(baselineKey, json(synced));
        Set<String> categories = new TreeSet<>(local.keySet());
        categories.addAll(synced.keySet());
        for (String category : categories) {
            List<String> before = local.get(category);
            List<String> after = synced.get(category);
            if (!Objects.equals(before, after) && Objects.equals(latest.get(category), before)) {
                put(edit, category, after);
            }
        }
        if (!edit.commit()) throw new IOException("无法保存动作顺序同步进度");
    }
}
