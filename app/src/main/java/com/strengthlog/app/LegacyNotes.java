package com.strengthlog.app;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LegacyNotes {
    private static final Pattern DATE = Pattern.compile(
        "^\\s*(?:#{1,6}\\s*|[0-9]+[.、]\\s*)?(20[0-9]{6})(?![0-9])\\s*(.*)$");
    private static final Pattern EXERCISE = Pattern.compile(
        "^\\s*(.+?)\\s*[:：]\\s*([0-9]+(?:\\s*[+＋]\\s*[0-9]+)*)(\\s*[（(].*)?\\s*$");
    private static final Pattern WEIGHT = Pattern.compile(
        "^(.+?)\\s*([0-9]+(?:\\.[0-9]+)?)\\s*kg\\s*$", Pattern.CASE_INSENSITIVE);

    static List<Training.Workout> read(String input, Function<String, UUID> exerciseId) {
        List<Training.Workout> records = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        LocalDate date = null;
        String category = "";
        int index = 0;
        for (String line : Markdown.normalize(input).split("\n", -1)) {
            Matcher match = DATE.matcher(line);
            if (match.matches()) {
                LocalDate parsedDate = parseDate(match.group(1));
                if (parsedDate != null) {
                    if (date != null) records.add(record(date, category, lines, index++, exerciseId));
                    date = parsedDate;
                    category = Training.singleLine(match.group(2));
                    lines.clear();
                    continue;
                }
            }
            if (date != null) lines.add(line);
        }
        if (date != null) records.add(record(date, category, lines, index, exerciseId));
        return records;
    }

    static UUID stableExerciseId(String name) {
        return stableId("legacy-exercise\n" + name);
    }

    private static LocalDate parseDate(String date) {
        try {
            return LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static Training.Workout record(LocalDate date, String category, List<String> lines,
        int index, Function<String, UUID> exerciseId) {
        UUID id = stableId("legacy-workout\n" + date + "\n" + category + "\n"
            + index + "\n" + String.join("\n", lines).trim());
        Training.Workout workout = new Training.Workout(id, date);
        workout.category = category;
        List<String> notes = new ArrayList<>();

        for (String line : lines) {
            Matcher match = EXERCISE.matcher(line);
            if (!match.matches()) {
                notes.add(line);
                continue;
            }
            String name = match.group(1).trim();
            Matcher weight = WEIGHT.matcher(name);
            Training.Mode mode;
            String kg = "";
            if (weight.matches()) {
                name = weight.group(1).trim();
                kg = weight.group(2);
                mode = name.contains("负重") ? Training.Mode.ADDED : Training.Mode.EXTERNAL;
            } else if (name.matches(".*[0-9].*") || name.toLowerCase(java.util.Locale.ROOT).contains("kg")) {
                notes.add(line);
                continue;
            } else {
                mode = name.contains("自重") ? Training.Mode.BODY : Training.Mode.UNKNOWN;
            }

            List<Training.Set> sets = new ArrayList<>();
            try {
                for (String reps : match.group(2).split("\\s*[+＋]\\s*")) {
                    Training.Set set = new Training.Set();
                    set.mode = mode;
                    set.scope = Training.Scope.UNKNOWN;
                    set.kg = kg;
                    set.reps = reps;
                    set.normalizedKg();
                    set.repetitions();
                    sets.add(set);
                }
            } catch (IllegalArgumentException ex) {
                notes.add(line);
                continue;
            }

            UUID idForMovement = exerciseId.apply(name);
            Training.Movement last = workout.movements.isEmpty() ? null
                : workout.movements.get(workout.movements.size() - 1);
            if (last == null || !last.exerciseId.equals(idForMovement)) {
                last = new Training.Movement(idForMovement, name);
                workout.movements.add(last);
            }
            int firstSet = last.sets.size() + 1;
            last.sets.addAll(sets);
            if (match.group(3) != null) {
                notes.add(name + "（第 " + firstSet + (sets.size() > 1 ? "–" + last.sets.size() : "")
                    + " 组）" + match.group(3).trim());
            }
        }

        workout.notes = String.join("\n", notes).trim().replaceAll("\n{3,}", "\n\n");
        return workout;
    }

    private static UUID stableId(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }
}
