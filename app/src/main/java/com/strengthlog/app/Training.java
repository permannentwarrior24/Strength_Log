package com.strengthlog.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

final class Training {
    private static final Pattern DECIMAL = Pattern.compile("(?:[0-9]{1,9}(?:[.][0-9]{0,8})?|[.][0-9]{1,8})");
    private static final Pattern REPS = Pattern.compile("[0-9]{1,6}");

    enum Mode {
        BODY("自重", false), ADDED("自重加负重", true), EXTERNAL("外部重量", true),
        ASSISTED("辅助重量", true), UNKNOWN("未注明", false);

        final String label;
        final boolean weighted;

        Mode(String label, boolean weighted) {
            this.label = label;
            this.weighted = weighted;
        }

        static Mode fromLabel(String label) {
            for (Mode mode : values()) if (mode.label.equals(label)) return mode;
            throw new IllegalArgumentException("未知重量类型：" + label);
        }
    }

    enum Scope {
        TOTAL("总重"), SINGLE("单只"), UNKNOWN("未注明");

        final String label;

        Scope(String label) {
            this.label = label;
        }

        static Scope fromLabel(String label) {
            for (Scope scope : values()) if (scope.label.equals(label)) return scope;
            throw new IllegalArgumentException("未知重量口径：" + label);
        }
    }

    static final class Set {
        Mode mode = Mode.EXTERNAL;
        Scope scope = Scope.TOTAL;
        String kg = "";
        String reps = "";
        boolean inheritedKg;

        boolean blank() {
            return reps.trim().isEmpty() && (kg.trim().isEmpty() || inheritedKg);
        }

        Set copy() {
            Set copy = new Set();
            copy.mode = mode;
            copy.scope = scope;
            copy.kg = kg;
            copy.reps = reps;
            copy.inheritedKg = inheritedKg;
            return copy;
        }

        String normalizedKg() {
            if (!mode.weighted) return "";
            String value = kg.trim();
            if (!DECIMAL.matcher(value).matches()) {
                throw new IllegalArgumentException("请填写有效的 kg 重量，最多 8 位小数");
            }
            BigDecimal number = new BigDecimal(value);
            return number.stripTrailingZeros().toPlainString();
        }

        int repetitions() {
            String value = reps.trim();
            if (!REPS.matcher(value).matches() || Integer.parseInt(value) == 0) {
                throw new IllegalArgumentException("请填写大于 0 的整数次数");
            }
            return Integer.parseInt(value);
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("mode", mode.name()).put("scope", scope.name())
                .put("kg", kg).put("reps", reps).put("inheritedKg", inheritedKg);
        }

        static Set fromJson(JSONObject json) throws JSONException {
            Set set = new Set();
            set.mode = Mode.valueOf(json.getString("mode"));
            set.scope = Scope.valueOf(json.getString("scope"));
            set.kg = json.getString("kg");
            set.reps = json.getString("reps");
            set.inheritedKg = json.optBoolean("inheritedKg");
            return set;
        }
    }

    static final class Exercise {
        final UUID id;
        String name;

        Exercise(UUID id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    static final class Movement {
        UUID exerciseId;
        String name;
        final List<Set> sets = new ArrayList<>();

        Movement(UUID exerciseId, String name) {
            this.exerciseId = exerciseId;
            this.name = name;
        }

        JSONObject json() throws JSONException {
            JSONArray values = new JSONArray();
            for (Set set : sets) values.put(set.json());
            return new JSONObject().put("id", exerciseId.toString()).put("name", name)
                .put("sets", values);
        }

        static Movement fromJson(JSONObject json) throws JSONException {
            Movement movement = new Movement(UUID.fromString(json.getString("id")), json.getString("name"));
            JSONArray values = json.getJSONArray("sets");
            for (int i = 0; i < values.length(); i++) movement.sets.add(Set.fromJson(values.getJSONObject(i)));
            return movement;
        }
    }

    static final class Workout {
        final UUID id;
        LocalDate date;
        String category = "";
        String notes = "";
        final List<Movement> movements = new ArrayList<>();

        Workout(UUID id, LocalDate date) {
            this.id = id;
            this.date = date;
        }

        int setCount() {
            int count = 0;
            for (Movement movement : movements) {
                for (Set set : movement.sets) if (!set.reps.trim().isEmpty()) count++;
            }
            return count;
        }

        String filename() {
            return date + "_" + id + ".md";
        }

        JSONObject json() throws JSONException {
            JSONArray items = new JSONArray();
            for (Movement movement : movements) items.put(movement.json());
            return new JSONObject().put("id", id.toString()).put("date", date.toString())
                .put("category", category).put("notes", notes).put("movements", items);
        }

        static Workout fromJson(JSONObject json) throws JSONException {
            Workout workout = new Workout(UUID.fromString(json.getString("id")),
                LocalDate.parse(json.getString("date")));
            workout.category = json.getString("category");
            workout.notes = json.getString("notes");
            JSONArray items = json.getJSONArray("movements");
            for (int i = 0; i < items.length(); i++) workout.movements.add(Movement.fromJson(items.getJSONObject(i)));
            return workout;
        }
    }

    static final class Template {
        final UUID id;
        String name = "";
        String category = "";
        final List<UUID> exerciseIds = new ArrayList<>();

        Template(UUID id) {
            this.id = id;
        }

        JSONObject json() throws JSONException {
            JSONArray items = new JSONArray();
            for (UUID exerciseId : exerciseIds) items.put(exerciseId.toString());
            return new JSONObject().put("id", id.toString()).put("name", name)
                .put("category", category).put("exercises", items);
        }

        static Template fromJson(JSONObject json) throws JSONException {
            Template template = new Template(UUID.fromString(json.getString("id")));
            template.name = json.getString("name");
            template.category = json.getString("category");
            JSONArray items = json.getJSONArray("exercises");
            for (int i = 0; i < items.length(); i++) template.exerciseIds.add(UUID.fromString(items.getString(i)));
            return template;
        }
    }

    static String singleLine(String value) {
        return value.replace('\r', ' ').replace('\n', ' ').trim();
    }
}
