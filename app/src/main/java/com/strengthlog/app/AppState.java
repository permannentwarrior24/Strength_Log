package com.strengthlog.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class AppState {
    private static final String EXERCISE_ORDER = "exercise_order:";
    final SharedPreferences prefs;
    final Set<String> exercises = new LinkedHashSet<>();
    final Map<UUID, Training.Template> templates = new LinkedHashMap<>();
    final Map<String, String> defaultExerciseCategories;
    Map<String, String> exerciseCategories;
    private final AtomicFile draftFile;

    static final class Draft {
        final Training.Workout workout;
        final Library.Entry original;
        final String directory;

        Draft(Training.Workout workout, Library.Entry original, String directory) {
            this.workout = workout;
            this.original = original;
            this.directory = directory;
        }
    }

    AppState(Context context) throws JSONException, IOException {
        prefs = preferences(context);
        defaultExerciseCategories = ExerciseCategories.defaults(context);
        loadExerciseCategories();
        draftFile = new AtomicFile(new File(context.getFilesDir(), "draft.json"));
        JSONArray catalog = new JSONArray(prefs.getString("exercises", "[]"));
        Map<String, String> legacyNames = new LinkedHashMap<>();
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject item = catalog.optJSONObject(i);
            String name = item == null ? catalog.getString(i) : item.getString("name");
            exercises.add(name);
            if (item != null) legacyNames.put(item.getString("id"), name);
        }
        JSONArray saved = new JSONArray(prefs.getString("templates", "[]"));
        for (int i = 0; i < saved.length(); i++) {
            JSONObject item = saved.getJSONObject(i);
            Training.Template template = new Training.Template(UUID.fromString(item.getString("id")));
            template.name = item.getString("name");
            template.category = item.getString("category");
            JSONArray names = item.optJSONArray("exerciseNames");
            if (names != null) {
                for (int j = 0; j < names.length(); j++) template.exercises.add(names.getString(j));
            } else {
                JSONArray ids = item.getJSONArray("exercises");
                for (int j = 0; j < ids.length(); j++) {
                    String name = legacyNames.get(ids.getString(j));
                    if (name != null && !template.exercises.contains(name)) template.exercises.add(name);
                }
            }
            templates.put(template.id, template);
        }
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("strengthlog", Context.MODE_PRIVATE);
    }

    Uri tree() {
        String value = prefs.getString("directory", "");
        return value.isEmpty() ? null : Uri.parse(value);
    }

    void persistCatalog() throws JSONException, IOException {
        persistCatalog(null, null, null);
    }

    void loadExerciseCategories() throws JSONException {
        exerciseCategories = ExerciseCategories.read(prefs, ExerciseCategories.PREF_KEY, defaultExerciseCategories);
    }

    void persistCatalog(Map<String, String> categories, String before, String name) throws JSONException, IOException {
        JSONArray list = new JSONArray();
        for (String exercise : exercises) list.put(exercise);
        JSONArray saved = new JSONArray();
        for (Training.Template template : templates.values()) saved.put(template.json());
        SharedPreferences.Editor edit = prefs.edit()
            .putString("exercises", list.toString()).putString("templates", saved.toString());
        if (categories != null) edit.putString(ExerciseCategories.PREF_KEY, ExerciseCategories.json(categories));
        if (before != null) {
            String oldCategory = exerciseCategories.getOrDefault(before, "");
            List<String> order = readExerciseOrder(oldCategory);
            int index = order.indexOf(before);
            if (index >= 0) {
                if (oldCategory.equals(categories.get(name))) order.set(index, name);
                else order.remove(index);
                edit.putString(EXERCISE_ORDER + oldCategory, new JSONArray(order).toString());
            }
        }
        if (!edit.commit()) {
            throw new IOException("无法保存动作和模板");
        }
        if (categories != null) exerciseCategories = categories;
    }

    List<String> orderedExercises(String category, List<String> names) {
        Set<String> ordered = new LinkedHashSet<>(readExerciseOrder(category));
        ordered.retainAll(names);
        ordered.addAll(names);
        return new ArrayList<>(ordered);
    }

    void saveExerciseOrder(String category, List<String> names) throws IOException {
        if (!prefs.edit().putString(EXERCISE_ORDER + category, new JSONArray(names).toString()).commit()) {
            throw new IOException("无法保存动作顺序");
        }
    }

    private List<String> readExerciseOrder(String category) {
        try {
            JSONArray saved = new JSONArray(prefs.getString(EXERCISE_ORDER + category, "[]"));
            List<String> names = new ArrayList<>();
            for (int i = 0; i < saved.length(); i++) names.add(saved.getString(i));
            return names;
        } catch (JSONException ex) {
            return new ArrayList<>();
        }
    }

    Draft readDraft() throws IOException, JSONException {
        byte[] bytes;
        try {
            bytes = draftFile.readFully();
        } catch (FileNotFoundException ex) {
            if (!draftFile.getBaseFile().exists()) return null;
            throw ex;
        }
        JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        Library.Entry original = null;
        JSONObject entry = json.optJSONObject("original");
        if (entry != null) {
            String content = entry.getString("text");
            original = new Library.Entry(entry.getString("filename"), entry.optString("path", null),
                content, Markdown.read(content));
        }
        return new Draft(Training.Workout.fromJson(json.getJSONObject("workout")), original,
            json.optString("directory", ""));
    }

    void saveDraft(Draft draft) throws IOException, JSONException {
        JSONObject json = new JSONObject().put("workout", draft.workout.json()).put("directory", draft.directory);
        if (draft.original != null) {
            json.put("original", new JSONObject().put("filename", draft.original.filename)
                .put("path", draft.original.path).put("text", draft.original.text));
        }
        FileOutputStream stream = draftFile.startWrite();
        try {
            stream.write(json.toString().getBytes(StandardCharsets.UTF_8));
            draftFile.finishWrite(stream);
        } catch (IOException | RuntimeException ex) {
            draftFile.failWrite(stream);
            throw ex;
        }
    }

    void clearDraft() {
        draftFile.delete();
    }
}
