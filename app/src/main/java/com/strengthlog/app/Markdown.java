package com.strengthlog.app;

import java.time.LocalDate;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Markdown {
    static final String TITLE = "# 训练记录";
    static final String VERSION = "<!-- strength-log: 1 -->";
    private static final String HEADER = "| 组 | 重量类型 | 重量 (kg) | 口径 | 次数 |";
    private static final String DIVIDER = "| --- | --- | --- | --- | --- |";
    private static final String PUNCTUATION = "\\*_[]<>\u0060|";
    private static final Pattern ROW = Pattern.compile(
        "\\|\\s*([0-9]+)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([0-9]+)\\s*\\|");

    static String write(Training.Workout workout) {
        StringBuilder out = new StringBuilder(512);
        out.append(TITLE).append('\n').append(VERSION).append("\n\n")
            .append("- 日期：").append(workout.date).append('\n')
            .append("- 类别：").append(escape(Training.singleLine(workout.category))).append('\n')
            .append("- 记录 ID：").append(workout.id).append("\n\n")
            .append("## 动作\n\n");

        int total = 0;
        for (Training.Movement movement : workout.movements) {
            int count = 0;
            for (Training.Set set : movement.sets) {
                if (set.blank()) continue;
                try {
                    String kg = set.normalizedKg();
                    int repetitions = set.repetitions();
                    if (count == 0) {
                        out.append("### ").append(escape(Training.singleLine(movement.name))).append('\n')
                            .append("<!-- exercise: ").append(movement.exerciseId).append(" -->\n\n")
                            .append(HEADER).append('\n').append(DIVIDER).append('\n');
                    }
                    out.append("| ").append(++count).append(" | ").append(set.mode.label)
                        .append(" | ").append(kg.isEmpty() ? "—" : kg)
                        .append(" | ").append(kg.isEmpty() ? "—" : set.scope.label)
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
        return out.append("## 感受与备注\n\n").append(normalizeLines(workout.notes)).toString();
    }

    static Training.Workout read(String markdown) {
        String[] lines = normalize(markdown).split("\n", -1);
        if (lines.length < 10 || !TITLE.equals(lines[0]) || !VERSION.equals(lines[1])) {
            throw new IllegalArgumentException("不是支持的 Strength Log Markdown");
        }

        int cursor = skipBlanks(lines, 2);
        if (cursor + 2 >= lines.length) throw invalid();
        LocalDate date = LocalDate.parse(field(lines[cursor++], "- 日期："));
        String category = unescape(field(lines[cursor++], "- 类别："));
        UUID id = UUID.fromString(field(lines[cursor++], "- 记录 ID："));
        Training.Workout workout = new Training.Workout(id, date);
        workout.category = category;

        cursor = skipBlanks(lines, cursor);
        if (cursor >= lines.length || !lines[cursor++].equals("## 动作")) throw invalid();
        cursor = skipBlanks(lines, cursor);

        while (cursor < lines.length && lines[cursor].startsWith("### ")) {
            String name = unescape(field(lines[cursor++], "### "));
            if (name.trim().isEmpty() || cursor >= lines.length) throw invalid();
            String identity = field(lines[cursor++], "<!-- exercise: ");
            if (!identity.endsWith(" -->")) throw invalid();
            Training.Movement movement = new Training.Movement(
                UUID.fromString(identity.substring(0, identity.length() - 4)), name);
            workout.movements.add(movement);

            cursor = skipBlanks(lines, cursor);
            if (cursor + 1 >= lines.length || !HEADER.equals(lines[cursor++])
                || !DIVIDER.equals(lines[cursor++])) throw invalid();

            while (cursor < lines.length && lines[cursor].startsWith("|")) {
                Matcher row = ROW.matcher(lines[cursor++]);
                if (!row.matches() || Integer.parseInt(row.group(1)) != movement.sets.size() + 1) throw invalid();
                Training.Set set = new Training.Set();
                set.mode = Training.Mode.fromLabel(row.group(2).trim());
                String kg = row.group(3).trim();
                String scope = row.group(4).trim();
                if (set.mode.weighted) {
                    set.kg = kg;
                    set.scope = Training.Scope.fromLabel(scope);
                    set.normalizedKg();
                } else if (!"—".equals(kg) || !"—".equals(scope)) {
                    throw invalid();
                }
                set.reps = row.group(5);
                set.repetitions();
                movement.sets.add(set);
            }
            if (movement.sets.isEmpty()) throw invalid();
            cursor = skipBlanks(lines, cursor);
        }

        if (cursor >= lines.length || !"## 感受与备注".equals(lines[cursor++])) throw invalid();
        if (cursor < lines.length && lines[cursor].isEmpty()) cursor++;
        StringBuilder notes = new StringBuilder();
        for (int i = cursor; i < lines.length; i++) {
            if (i > cursor) notes.append('\n');
            notes.append(lines[i]);
        }
        workout.notes = notes.toString();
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
