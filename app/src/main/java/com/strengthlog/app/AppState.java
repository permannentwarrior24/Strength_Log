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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

final class AppState {
    final SharedPreferences prefs;
    final Map<UUID, Training.Exercise> exercises = new LinkedHashMap<>();
    final Map<UUID, Training.Template> templates = new LinkedHashMap<>();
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

    AppState(Context context) throws JSONException {
        prefs = preferences(context);
        draftFile = new AtomicFile(new File(context.getFilesDir(), "draft.json"));
        JSONArray catalog = new JSONArray(prefs.getString("exercises", "[]"));
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject item = catalog.getJSONObject(i);
            UUID id = UUID.fromString(item.getString("id"));
            exercises.put(id, new Training.Exercise(id, item.getString("name")));
        }
        JSONArray saved = new JSONArray(prefs.getString("templates", "[]"));
        for (int i = 0; i < saved.length(); i++) {
            Training.Template template = Training.Template.fromJson(saved.getJSONObject(i));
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

    Training.Exercise find(String name) {
        for (Training.Exercise exercise : exercises.values()) {
            if (exercise.name.equals(name)) return exercise;
        }
        return null;
    }

    String name(Training.Movement movement) {
        Training.Exercise item = exercises.get(movement.exerciseId);
        return item == null ? movement.name : item.name;
    }

    void persistCatalog() throws JSONException, IOException {
        JSONArray list = new JSONArray();
        for (Training.Exercise exercise : exercises.values()) {
            list.put(new JSONObject().put("id", exercise.id.toString()).put("name", exercise.name));
        }
        JSONArray saved = new JSONArray();
        for (Training.Template template : templates.values()) saved.put(template.json());
        if (!prefs.edit().putString("exercises", list.toString()).putString("templates", saved.toString()).commit()) {
            throw new IOException("无法保存动作和模板");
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
            original = new Library.Entry(entry.getString("filename"), null, content, Markdown.read(content));
        }
        return new Draft(Training.Workout.fromJson(json.getJSONObject("workout")), original,
            json.optString("directory", ""));
    }

    void saveDraft(Draft draft) throws IOException, JSONException {
        JSONObject json = new JSONObject().put("workout", draft.workout.json()).put("directory", draft.directory);
        if (draft.original != null) {
            json.put("original", new JSONObject().put("filename", draft.original.filename)
                .put("text", draft.original.text));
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
