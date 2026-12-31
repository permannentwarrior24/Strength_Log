package com.strengthlog.app;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Markdown {
    static final String TITLE = "# 训练记录";
    static final String VERSION = "<!-- strength-log: 2 -->";
    static final String ARCHIVE = "<!-- strength-log-archive: 2 -->";
    static final String WORKOUT_START = "<!-- strength-log-workout -->\n";
    private static final String LEGACY_VERSION = "<!-- strength-log: 1 -->";
    private static final String HEADER = "| 组 | 重量类型 | 总重量 (kg) | 次数 |";
    private static final String LEGACY_HEADER = "| 组 | 重量类型 | 重量 (kg) | 口径 | 次数 |";
    private static final String DIVIDER = "| --- | --- | --- | --- |";
    private static final String LEGACY_DIVIDER = "| --- | --- | --- | --- | --- |";
    private static final String PUNCTUATION = "\\*_[]<>\u0060|";
    private static final Pattern ROW = Pattern.compile(
        "\\|\\s*([0-9]+)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([0-9]+)\\s*\\|");
    private static final Pattern LEGACY_ROW = Pattern.compile(
        "\\|\\s*([0-9]+)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([0-9]+)\\s*\\|");
    private static final Pattern SECTION_START = Pattern.compile("\n\n" + WORKOUT_START + "(?=## )");

    static String write(Training.Workout workout) {
        return TITLE + "\n" + VERSION + "\n\n" + writeSection(workout);
    }

    static String writeSection(Training.Workout workout) {
        StringBuilder out = new StringBuilder(512);
        out.append("## ").append(workout.date).append("\n\n")
            .append("- 类别：").append(escape(Training.singleLine(workout.category))).append('\n')
            .append("- 记录 ID：").append(workout.id).append("\n\n")
            .append("### 动作\n\n");

        int total = 0;
        for (Training.Movement movement : workout.movements) {
            int count = 0;
            for (Training.Set set : movement.sets) {
                if (set.blank()) continue;
                try {
                    String kg = set.normalizedKg();
                    int repetitions = set.repetitions();
                    if (count == 0) {
                        out.append("#### ").append(escape(Training.singleLine(movement.name))).append("\n\n")
                            .append(HEADER).append('\n').append(DIVIDER).append('\n');
                    }
                    out.append("| ").append(++count).append(" | ").append(set.mode.label)
                        .append(" | ").append(kg.isEmpty() ? "—" : kg)
                        .append(" | ").append(repetitions).append(" |\n");
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException(movement.name + " 第 " + (count + 1) + " 组：" + ex.getMessage());
                }
            }
            if (count > 0) out.append('\n');
            total += count;
        }
        if (total == 0 && workout.notes.trim().isEmpty()) {
            throw new IllegalArgumentException("请至少填写一组训练数据或一段备注");
        }
        return out.append("### 感受与备注\n\n").append(normalizeLines(workout.notes)).toString();
    }

    static Training.Workout read(String markdown) {
        String[] lines = normalize(markdown).split("\n", -1);
        if (lines.length < 2 || !TITLE.equals(lines[0])) {
            throw new IllegalArgumentException("不是支持的 Strength Log Markdown");
        }
        if (VERSION.equals(lines[1])) return readRecord(lines, skipBlanks(lines, 2), false);
        if (LEGACY_VERSION.equals(lines[1])) return readRecord(lines, skipBlanks(lines, 2), true);
        throw new IllegalArgumentException("不是支持的 Strength Log Markdown 版本");
    }

    static List<Training.Workout> readImport(String input) {
        String text = normalize(input);
        int firstLine = text.indexOf('\n');
        if (firstLine >= 0 && text.startsWith(ARCHIVE + "\n", firstLine + 1)) {
            List<Training.Workout> workouts = new ArrayList<>();
            Matcher sections = SECTION_START.matcher(text);
            int start = -1;
            while (sections.find()) {
                if (start >= 0) workouts.add(readRecord(text.substring(start, sections.start()).split("\n", -1), 0, false));
                start = sections.end();
            }
            if (start >= 0) workouts.add(readRecord(text.substring(start).split("\n", -1), 0, false));
            return workouts;
        }
        if (text.startsWith(TITLE + "\n")) return java.util.Collections.singletonList(read(text));
        return LegacyNotes.read(text);
    }

    private static Training.Workout readRecord(String[] lines, int cursor, boolean legacy) {
        if (cursor + 2 >= lines.length) throw invalid();
        LocalDate date = LocalDate.parse(field(lines[cursor++], legacy ? "- 日期：" : "## "));
        if (!legacy) cursor = skipBlanks(lines, cursor);
        if (cursor + 1 >= lines.length) throw invalid();
        String category = unescape(field(lines[cursor++], "- 类别："));
        UUID id = UUID.fromString(field(lines[cursor++], "- 记录 ID："));
        Training.Workout workout = new Training.Workout(id, date);
        workout.category = category;

        cursor = skipBlanks(lines, cursor);
        String heading = legacy ? "## " : "### ";
        if (cursor >= lines.length || !lines[cursor++].equals(heading + "动作")) throw invalid();
        cursor = skipBlanks(lines, cursor);

        String exerciseHeading = "#" + heading;
        while (cursor < lines.length && lines[cursor].startsWith(exerciseHeading)) {
            String name = unescape(field(lines[cursor++], exerciseHeading));
            if (name.trim().isEmpty() || cursor >= lines.length) throw invalid();
            if (legacy && lines[cursor].startsWith("<!-- exercise: ") && lines[cursor].endsWith(" -->")) cursor++;
            Training.Movement movement = new Training.Movement(name);
            workout.movements.add(movement);

            cursor = skipBlanks(lines, cursor);
            if (cursor + 1 >= lines.length || !(legacy ? LEGACY_HEADER : HEADER).equals(lines[cursor++])
                || !(legacy ? LEGACY_DIVIDER : DIVIDER).equals(lines[cursor++])) throw invalid();

            while (cursor < lines.length && lines[cursor].startsWith("|")) {
                Matcher row = (legacy ? LEGACY_ROW : ROW).matcher(lines[cursor++]);
                if (!row.matches() || Integer.parseInt(row.group(1)) != movement.sets.size() + 1) throw invalid();
                Training.Set set = new Training.Set();
                set.mode = Training.Mode.fromLabel(row.group(2).trim());
                String kg = row.group(3).trim();
                if (set.mode.weighted) {
                    set.kg = kg;
                    set.normalizedKg();
                    if (legacy && "单只".equals(row.group(4).trim())) {
                        workout.preserveSingleWeight(name, movement.sets.size() + 1, set);
                    }
                } else if (!"—".equals(kg)) {
                    throw invalid();
                }
                set.reps = row.group(legacy ? 5 : 4);
                set.repetitions();
                movement.sets.add(set);
            }
            if (movement.sets.isEmpty()) throw invalid();
            cursor = skipBlanks(lines, cursor);
        }

        if (cursor >= lines.length || !(heading + "感受与备注").equals(lines[cursor++])) throw invalid();
        if (cursor < lines.length && lines[cursor].isEmpty()) cursor++;
        StringBuilder notes = new StringBuilder();
        for (int i = cursor; i < lines.length; i++) {
            if (i > cursor) notes.append('\n');
            notes.append(lines[i]);
        }
        if (notes.length() > 0) {
            workout.notes = workout.notes.isEmpty() ? notes.toString() : notes + "\n\n" + workout.notes;
        }
        return workout;
    }

    static String normalize(String text) {
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        return normalizeLines(text);
    }

    private static String normalizeLines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static int skipBlanks(String[] lines, int cursor) {
        while (cursor < lines.length && lines[cursor].trim().isEmpty()) cursor++;
        return cursor;
    }

    private static String field(String line, String prefix) {
        if (!line.startsWith(prefix)) throw invalid();
        return line.substring(prefix.length());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("训练记录结构有误");
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            if (PUNCTUATION.indexOf(c) >= 0) out.append('\\');
            out.append(c);
        }
        return out.toString();
    }

    private static String unescape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length() && PUNCTUATION.indexOf(value.charAt(i + 1)) >= 0) {
                c = value.charAt(++i);
            }
            out.append(c);
        }
        return out.toString();
    }
}
