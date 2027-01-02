package com.strengthlog.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final int DIRECTORY = 100;
    private static final int SAVE_DIRECTORY = 101;
    private static final int IMPORT = 102;
    private static final int IMPORT_DIRECTORY = 103;
    private static final int TEXT = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
    private static final int MULTILINE = TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("M 月 d 日 EEEE", Locale.SIMPLIFIED_CHINESE);
    private static final String[] CATEGORIES = {"上肢", "下肢", "胸部", "背部", "全身"};
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private AppState state;
    private AppState.Draft draft;
    private boolean busy;
    private boolean editingLocked;
    private boolean cleanHistoryView;
    private boolean draftWriteFailed;
    private Training.Set focusSet;
    private EditText focusReps;
    private Library.Scan scan = new Library.Scan();
    private String scanError = "";
    private Uri scannedTree;
    private Ui ui;
    private LinearLayout root;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView draftCount;
    private TextView draftStatus;
    private TextView syncStatus;
    private ExerciseBrowser exerciseManager;
    private ExerciseBrowser exercisePicker;
    private LinearLayout historyItems;
    private LinearLayout calendarBody;
    private String query = "";
    private YearMonth month = YearMonth.now();
    private Page page = Page.HOME;
    private Page editorReturn = Page.HOME;

    private enum Page { HOME, HISTORY, TEMPLATES, SETTINGS, EDITOR, EXERCISES, TEMPLATE_EDIT }

    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener = (prefs, key) -> {
        if ("github_status".equals(key) && syncStatus != null) {
            syncStatus.setText(prefs.getString(key, "尚未同步"));
        }
        if (ExerciseCategories.PREF_KEY.equals(key)) {
            try {
                state.loadExerciseCategories();
                if (page == Page.EXERCISES && exerciseManager != null) exerciseManager.refresh();
                if (exercisePicker != null) exercisePicker.refresh();
            } catch (Exception ex) {
                message("动作分类读取失败：" + errorMessage(ex));
            }
        }
        if (key != null && key.startsWith(ExerciseOrder.PREF_PREFIX)) {
            if (page == Page.EXERCISES && exerciseManager != null) exerciseManager.renderList();
            if (exercisePicker != null) exercisePicker.renderList();
        }
    };

    @Override protected void attachBaseContext(Context base) {
        Configuration localized = new Configuration();
        localized.setLocale(Locale.SIMPLIFIED_CHINESE);
        super.attachBaseContext(base.createConfigurationContext(localized));
    }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            state = new AppState(this);
            draft = state.readDraft();
        } catch (Exception ex) {
            if (state == null) {
                new AlertDialog.Builder(this).setTitle("无法打开 Strength Log")
                    .setMessage(errorMessage(ex)).setPositiveButton("关闭", (d, w) -> finish()).show();
                return;
            }
            draftWriteFailed = true;
            message("草稿读取失败：" + errorMessage(ex));
        }
        state.prefs.registerOnSharedPreferenceChangeListener(preferenceListener);
        applyTheme();
        show(Page.HOME);
    }

    @Override protected void onResume() {
        super.onResume();
        if (state != null && (page == Page.HOME || page == Page.HISTORY)) reload(false);
    }

    @Override protected void onDestroy() {
        if (state != null) state.prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener);
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (state != null && "系统".equals(state.prefs.getString("theme", "系统"))
            && ui.dark != systemDark()) {
            applyTheme();
            show(page == Page.TEMPLATE_EDIT ? Page.TEMPLATES : page);
        }
    }

    @Override public void onBackPressed() {
        if (editingLocked) return;
        switch (page) {
            case EDITOR -> leaveEditor();
            case TEMPLATE_EDIT -> show(Page.TEMPLATES);
            case EXERCISES -> show(Page.TEMPLATES);
            case HOME -> super.onBackPressed();
            default -> navigate(Page.HOME);
        }
    }

    private boolean systemDark() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    }

    private void applyTheme() {
        String theme = state.prefs.getString("theme", "系统");
        ui = new Ui(this, "深色".equals(theme) || ("系统".equals(theme) && systemDark()));
        getWindow().setStatusBarColor(ui.background);
        getWindow().setNavigationBarColor(ui.background);
        getWindow().setBackgroundDrawable(new ColorDrawable(ui.background));
        getWindow().getDecorView().setSystemUiVisibility(ui.dark ? 0 :
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(new ContextThemeWrapper(this, ui.dark
            ? R.style.AppDialog : R.style.AppDialogLight));
    }

    private void navigate(Page destination) {
        show(destination);
        if (destination == Page.HOME || destination == Page.HISTORY) reload(false);
    }

    private void show(Page destination) {
        if (destination == Page.EDITOR && draft == null) destination = Page.HOME;
        page = destination;
        draftCount = null;
        draftStatus = null;
        syncStatus = null;
        historyItems = null;
        calendarBody = null;
        exerciseManager = null;
        focusReps = null;
        root = ui.column();
        root.setBackgroundColor(ui.background);
        root.setFocusableInTouchMode(true);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        body = ui.column();
        ui.padding(body, 18, 12, 18, 22);
        scroll.addView(body, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        root.requestFocus();

        switch (destination) {
            case HOME -> home();
            case HISTORY -> history();
            case TEMPLATES -> templates();
            case SETTINGS -> settings();
            case EDITOR -> editor();
            case EXERCISES -> exercises();
            case TEMPLATE_EDIT -> { }
        }
        if (destination == Page.HOME || destination == Page.HISTORY || destination == Page.TEMPLATES
            || destination == Page.SETTINGS) nav(destination);
    }

    private void nav(Page selected) {
        LinearLayout bar = footer();
        Ui style = ui;
        tab(bar, "训练", Page.HOME, selected, style);
        tab(bar, "历史", Page.HISTORY, selected, style);
        tab(bar, "模板", Page.TEMPLATES, selected, style);
        tab(bar, "设置", Page.SETTINGS, selected, style);
    }

    private void tab(LinearLayout bar, String title, Page target, Page selected, Ui style) {
        boolean active = selected == target;
        TextView item = style.button(title, active ? style.soft : style.surface,
            active ? style.accent : style.secondary, () -> navigate(target));
        item.setSelected(active);
        style.weight(bar, item, bar.getChildCount() == 0 ? 0 : 6);
    }

    private LinearLayout footer() {
        View rule = new View(this);
        rule.setBackgroundColor(ui.line);
        root.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(1)));
        LinearLayout bar = ui.row();
        bar.setBackgroundColor(ui.surface);
        ui.padding(bar, 14, 8, 14, 8);
        ui.add(root, bar, 0);
        return bar;
    }

    private void title(String text, String detail) {
        ui.add(body, ui.text(text, 29, ui.text, true), 5);
        if (!detail.isEmpty()) ui.add(body, ui.text(detail, 14, ui.secondary, false), 3);
    }

    private void section(String name, int top) {
        ui.add(body, ui.text(name, 18, ui.text, true), top);
    }

    private void internalHeader(String title, Runnable back) {
        LinearLayout bar = ui.row();
        ui.width(bar, ui.button("‹", ui.soft, ui.accent, back), 48);
        bar.getChildAt(0).setContentDescription("返回");
        ui.weight(bar, ui.text(title, 24, ui.text, true), 14);
        ui.add(body, bar, 0);
    }

    private TextView primary(String label, Runnable action) {
        return ui.button(label, ui.accent, ui.onAccent, action);
    }

    private TextView secondary(String label, Runnable action) {
        return ui.button(label, ui.soft, ui.accent, action);
    }

    private void home() {
        title("Strength Log", LocalDate.now().format(SHORT_DATE));
        LinearLayout hero = ui.column();
        ui.padding(hero, 18, 17, 18, 17);
        hero.setBackground(ui.shape(ui.soft, ui.line, 18));
        ui.add(hero, ui.text(draft == null ? "开始训练" : "继续训练", 28, ui.text, true), 0);

        if (draft == null) {
            ui.add(hero, ui.text("选择模板，或直接记录今天的动作。", 14, ui.secondary, false), 5);
            ui.add(hero, primary("开始自由训练", () -> newWorkout(null)), 17);
            ui.add(hero, ui.button("选择训练模板", ui.surface, ui.accent, this::pickTemplate), 8);
        } else {
            String category = draft.workout.category.isEmpty() ? "自由训练" : draft.workout.category;
            ui.add(hero, ui.text(draft.workout.date + "  ·  " + category + "  ·  " + draft.workout.setCount() + " 组",
                14, ui.secondary, false), 5);
            ui.add(hero, primary("继续草稿", () -> {
                editorReturn = Page.HOME;
                show(Page.EDITOR);
            }), 17);
            ui.add(hero, ui.button("放弃草稿", ui.surface, ui.alert, this::discardDraft), 8);
        }
        ui.add(body, hero, 19);

        section("最近训练", 24);
        if (scan.entries.isEmpty()) {
            LinearLayout empty = ui.card();
            ui.add(empty, ui.text("还没有训练记录", 17, ui.text, true), 0);
            if (state.tree() == null) {
                ui.add(empty, ui.text("选择手机上的 Markdown 保存目录。", 14, ui.secondary, false), 6);
                ui.add(empty, secondary("选择保存目录", () -> pickDirectory(DIRECTORY)), 12);
            } else {
                ui.add(empty, ui.text("可以从设置导入已有的 Markdown 笔记。", 14, ui.secondary, false), 6);
            }
            ui.add(body, empty, 10);
        } else {
            for (int i = 0; i < Math.min(3, scan.entries.size()); i++) {
                ui.add(body, recordCard(scan.entries.get(i)), 9);
            }
            ui.add(body, secondary("查看全部历史", () -> navigate(Page.HISTORY)), 12);
        }
        displayScanErrors();
    }

    private void history() {
        title("历史记录", scan.entries.size() + " 次训练");
        EditText find = ui.field("搜索日期、类别或动作", query, TEXT, false);
        find.setContentDescription("搜索日期、类别或动作");
        ui.add(body, find, 15);
        calendarBody = ui.card();
        ui.add(body, calendarBody, 14);
        renderCalendar();
        historyItems = ui.column();
        ui.add(body, historyItems, 15);
        renderHistoryItems();
        Ui.watch(find, value -> {
            query = value;
            renderHistoryItems();
        });
        displayScanErrors();
    }

    private void renderCalendar() {
        calendarBody.removeAllViews();
        LinearLayout controls = ui.row();
        TextView prev = ui.button("‹", ui.soft, ui.accent, () -> changeMonth(-1));
        prev.setContentDescription("上个月");
        ui.width(controls, prev, 48);
        TextView heading = ui.button(month.getYear() + " 年 " + month.getMonthValue() + " 月",
            ui.surface, ui.text, () -> chooseDate(month.atDay(1), value -> {
                month = YearMonth.from(value);
                renderCalendar();
                showCalendarDay(value);
            }));
        heading.setContentDescription("选择日期 " + heading.getText());
        ui.weight(controls, heading, 6);
        TextView next = ui.button("›", ui.soft, ui.accent, () -> changeMonth(1));
        next.setContentDescription("下个月");
        LinearLayout.LayoutParams nextParams = new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48));
        nextParams.leftMargin = ui.dp(6);
        controls.addView(next, nextParams);
        ui.add(calendarBody, controls, 0);

        LinearLayout weekdays = ui.row();
        for (String day : new String[]{"一", "二", "三", "四", "五", "六", "日"}) {
            TextView weekday = ui.text(day, 12, ui.secondary, true);
            weekday.setGravity(Gravity.CENTER);
            ui.weight(weekdays, weekday, weekdays.getChildCount() == 0 ? 0 : 2);
        }
        ui.add(calendarBody, weekdays, 12);
        Map<LocalDate, Integer> days = new HashMap<>();
        for (Library.Entry entry : scan.entries) {
            if (YearMonth.from(entry.workout.date).equals(month)) days.merge(entry.workout.date, 1, Integer::sum);
        }
        int start = month.atDay(1).getDayOfWeek().getValue() - 1;
        int slots = start + month.lengthOfMonth();
        for (int slot = 0; slot < slots; slot += 7) {
            LinearLayout week = ui.row();
            week.setBaselineAligned(false);
            for (int col = 0; col < 7; col++) {
                LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, ui.dp(48), 1);
                cell.leftMargin = col == 0 ? 0 : ui.dp(2);
                int day = slot + col - start + 1;
                if (day < 1 || day > month.lengthOfMonth()) {
                    week.addView(new View(this), cell);
                    continue;
                }
                LocalDate date = month.atDay(day);
                int count = days.getOrDefault(date, 0);
                TextView item = ui.button(Integer.toString(day) + (count > 0 ? "·" : ""),
                    count > 0 ? ui.soft : ui.surface, count > 0 ? ui.accent : ui.text,
                    () -> showCalendarDay(date));
                item.setContentDescription(date + (count > 0 ? "，" + count + " 次训练" : ""));
                item.setTextSize(13);
                ui.padding(item, 1, 2, 1, 2);
                week.addView(item, cell);
            }
            ui.add(calendarBody, week, 3);
        }
    }

    private void changeMonth(int amount) {
        month = month.plusMonths(amount);
        renderCalendar();
    }

    private void showCalendarDay(LocalDate date) {
        if (getCurrentFocus() instanceof EditText) hideKeyboard();
        List<Library.Entry> records = new ArrayList<>();
        for (Library.Entry entry : scan.entries) {
            if (date.equals(entry.workout.date)) records.add(entry);
        }
        String title = date + " 的训练";
        if (records.size() == 1) {
            showCalendarRecord(title, records.get(0));
        } else if (records.size() > 1) {
            String[] paths = records.stream().map(entry -> entry.path).toArray(String[]::new);
            dialog().setTitle(title).setItems(paths, (d, index) -> showCalendarRecord(title, records.get(index)))
                .setNegativeButton("关闭", null).show();
        } else if (!scanError.isEmpty() || scan.filenames.contains(date + ".md")) {
            dialog().setTitle(title).setMessage(scanError.isEmpty() ? "当天的训练文件无法读取。" : scanError)
                .setPositiveButton("关闭", null).show();
        } else if (!waitingForHistory()) {
            dialog().setTitle(title).setMessage("当天没有训练记录。")
                .setNegativeButton("取消", null)
                .setPositiveButton("新增训练记录", (d, w) -> newWorkout(null, date)).show();
        }
    }

    private void showCalendarRecord(String title, Library.Entry entry) {
        Training.Workout workout = entry.workout;
        StringBuilder detail = new StringBuilder(workout.category.isEmpty() ? "自由训练" : workout.category);
        for (Training.Movement movement : workout.movements) {
            detail.append("\n\n").append(movement.name);
            for (int i = 0; i < movement.sets.size(); i++) {
                detail.append("\n第 ").append(i + 1).append(" 组  ").append(describeSet(movement.sets.get(i)));
            }
        }
        if (!workout.notes.isEmpty()) detail.append("\n\n感受与备注\n").append(workout.notes);
        dialog().setTitle(title).setView(scrollableText(detail.toString(), false))
            .setNegativeButton("关闭", null)
            .setPositiveButton("编辑训练", (d, w) -> openRecord(entry)).show();
    }

    private void renderHistoryItems() {
        if (historyItems == null) return;
        historyItems.removeAllViews();
        String term = query.trim().toLowerCase(Locale.ROOT);
        int hits = 0;
        for (Library.Entry entry : scan.entries) {
            Training.Workout workout = entry.workout;
            if (!term.isEmpty() && !matches(workout, term)) continue;
            ui.add(historyItems, recordCard(entry), hits == 0 ? 0 : 9);
            hits++;
        }
        if (hits == 0) ui.add(historyItems, ui.text("没有符合条件的训练记录", 15, ui.secondary, false), 4);
    }

    private boolean matches(Training.Workout workout, String term) {
        String date = workout.date.toString();
        if (date.contains(term) || date.replace("-", "").contains(term)
            || workout.category.toLowerCase(Locale.ROOT).contains(term)) return true;
        for (Training.Movement movement : workout.movements) {
            if (movement.name.toLowerCase(Locale.ROOT).contains(term)) return true;
        }
        return false;
    }

    private View recordCard(Library.Entry entry) {
        Training.Workout workout = entry.workout;
        LinearLayout card = ui.card();
        String category = workout.category.isEmpty() ? "自由训练" : workout.category;
        ui.add(card, ui.text(workout.date + "  ·  " + category, 17, ui.text, true), 0);
        List<String> names = new ArrayList<>();
        for (Training.Movement movement : workout.movements) names.add(movement.name);
        String summary = workout.setCount() + " 组";
        if (!names.isEmpty()) summary += "  ·  " + String.join("、", names);
        TextView detail = ui.text(summary, 14, ui.secondary, false);
        detail.setMaxLines(2);
        detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.add(card, detail, 5);
        if (scan.duplicates.contains(entry.filename)) {
            ui.add(card, ui.text(entry.path, 13, ui.secondary, false), 5);
        }
        card.setFocusable(true);
        card.setOnClickListener(v -> openRecord(entry));
        return card;
    }

    private void displayScanErrors() {
        if (!scanError.isEmpty()) ui.add(body, ui.text(scanError, 14, ui.alert, false), 14);
        if (!scan.errors.isEmpty()) {
            ui.add(body, ui.button("查看 " + scan.errors.size() + " 个读取问题", ui.surface, ui.alert, () -> {
                List<String> errors = new ArrayList<>();
                scan.errors.forEach((name, error) -> errors.add(name + "  " + error));
                showText("目录读取问题", String.join("\n\n", errors), false);
            }), 13);
        }
    }

    private void reload(boolean afterMutation) {
        Uri tree = state.tree();
        if (tree == null || busy) return;
        if (!tree.equals(scannedTree)) scan = new Library.Scan();
        String oldError = scanError;
        work(() -> new Library(this, tree).scan(), result -> {
            if (!tree.equals(state.tree())) return;
            boolean changed = afterMutation || !tree.equals(scannedTree) || !sameScan(scan, result) || !oldError.isEmpty();
            scan = result;
            scannedTree = tree;
            scanError = "";
            updateCatalog(result.entries);
            if (changed && page == Page.HOME) show(page);
            if (changed && page == Page.HISTORY) {
                if (getCurrentFocus() instanceof EditText) {
                    renderCalendar();
                    renderHistoryItems();
                } else {
                    show(page);
                }
            }
        }, ex -> {
            scanError = "无法读取保存目录：" + errorMessage(ex);
            if (page == Page.HOME || page == Page.HISTORY) show(page);
        });
    }

    private boolean sameScan(Library.Scan before, Library.Scan after) {
        if (before.entries.size() != after.entries.size() || !before.errors.equals(after.errors)
            || !before.filenames.equals(after.filenames) || !before.duplicates.equals(after.duplicates)) return false;
        for (int i = 0; i < before.entries.size(); i++) {
            Library.Entry old = before.entries.get(i);
            Library.Entry current = after.entries.get(i);
            if (!old.path.equals(current.path) || !old.text.equals(current.text)) return false;
        }
        return true;
    }

    private void updateCatalog(List<Library.Entry> entries) {
        boolean changed = false;
        for (Library.Entry entry : entries) {
            for (Training.Movement movement : entry.workout.movements) {
                changed |= state.exercises.add(movement.name);
            }
        }
        if (changed) saveCatalog();
    }

    private void newWorkout(Training.Template template) {
        newWorkout(template, LocalDate.now());
    }

    private void newWorkout(Training.Template template, LocalDate date) {
        if (draft != null) {
            draftInProgress(() -> {
                editorReturn = page;
                show(Page.EDITOR);
            });
            return;
        }
        if (template != null && waitingForHistory()) return;
        Training.Workout workout = new Training.Workout(date);
        if (template != null) {
            workout.category = template.category;
            for (String name : template.exercises) workout.movements.add(newMovement(name, workout.date));
        }
        editorReturn = page;
        cleanHistoryView = false;
        draft = new AppState.Draft(workout, null, "");
        persistDraft();
        show(Page.EDITOR);
    }

    private void pickTemplate() {
        if (state.templates.isEmpty()) {
            navigate(Page.TEMPLATES);
            return;
        }
        List<Training.Template> list = new ArrayList<>(state.templates.values());
        String[] names = list.stream().map(template -> template.name).toArray(String[]::new);
        dialog().setTitle("选择训练模板").setItems(names, (d, index) -> newWorkout(list.get(index))).show();
    }

    private void openRecord(Library.Entry entry) {
        if (isDraftSource(entry) && draft.directory.equals(state.tree().toString())) {
            editorReturn = page;
            show(Page.EDITOR);
            return;
        }
        if (draft != null) {
            showText(entry.workout.date + " 的训练", entry.text, true);
            return;
        }
        try {
            Training.Workout workout = Markdown.read(entry.text);
            editorReturn = page;
            draft = new AppState.Draft(workout, entry, state.tree().toString());
            cleanHistoryView = true;
            show(Page.EDITOR);
        } catch (Exception ex) {
            message(errorMessage(ex));
        }
    }

    private boolean isDraftSource(Library.Entry entry) {
        if (draft == null || draft.original == null) return false;
        return draft.original.path != null ? draft.original.path.equals(entry.path)
            : draft.original.filename.equals(entry.filename) && !scan.duplicates.contains(entry.filename);
    }

    private void draftInProgress(Runnable resume) {
        dialog().setTitle("还有一份训练草稿")
            .setMessage("保存或放弃这份草稿后，就可以开始另一条训练。")
            .setPositiveButton("继续草稿", (d, w) -> resume.run())
            .setNegativeButton("返回", null).show();
    }

    private void editor() {
        Training.Workout workout = draft.workout;
        internalHeader(draft.original == null ? "训练记录" : "编辑训练", this::leaveEditor);
        draftStatus = ui.text(cleanHistoryView ? draft.original.filename :
            draftWriteFailed ? "草稿保存失败" : "草稿已保存",
            13, draftWriteFailed ? ui.alert : ui.secondary, false);
        ui.add(body, draftStatus, 9);

        LinearLayout metadata = ui.card();
        LinearLayout labels = ui.row();
        ui.weight(labels, ui.text("训练日期", 13, ui.secondary, true), 0);
        ui.weight(labels, ui.text("训练类别", 13, ui.secondary, true), 8);
        ui.add(metadata, labels, 0);
        LinearLayout fields = ui.row();
        ui.weight(fields, secondary(workout.date.toString(), () -> chooseDate(workout.date, date -> {
            workout.date = date;
            refreshEditor();
        })), 0);
        TextView category = secondary(workout.category.isEmpty() ? "选择类别" : workout.category,
            () -> chooseCategory(workout.category, value -> {
                workout.category = value;
                refreshEditor();
            }));
        category.setMaxLines(2);
        ui.weight(fields, category, 8);
        ui.add(metadata, fields, 6);
        ui.add(body, metadata, 14);

        draftCount = ui.text("", 19, ui.text, true);
        updateEditorCount();
        ui.add(body, draftCount, 16);

        for (Training.Movement movement : workout.movements) ui.add(body, movementCard(workout, movement), 10);
        if (workout.movements.isEmpty()) {
            ui.add(body, ui.text("添加一个动作后即可记录重量和次数。", 14, ui.secondary, false), 3);
        }
        ui.add(body, secondary("+ 添加动作", () -> addMovement(workout)), 12);
        section("感受与备注", 22);
        EditText notes = ui.field("记录训练感受、下次注意事项…", workout.notes, MULTILINE, true);
        notes.setContentDescription("感受与备注");
        Ui.watch(notes, value -> {
            workout.notes = value;
            persistDraft();
        });
        ui.add(body, notes, 8);

        if (draft.original != null) {
            ui.add(body, ui.button("删除这次训练", ui.surface, ui.alert, this::deleteWorkout), 16);
        }
        ui.add(body, ui.button("放弃草稿", ui.surface, ui.secondary, this::discardDraft), 9);
        LinearLayout actions = footer();
        ui.weight(actions, secondary("Markdown 预览", this::preview), 0);
        ui.weight(actions, primary("保存训练", this::saveWorkout), 8);
    }

    private void addMovement(Training.Workout workout) {
        if (waitingForHistory()) return;
        pickExercise(exercise -> {
            if (workout.movements.stream().anyMatch(item -> item.name.equals(exercise))) {
                message("这个动作已在本次训练中，可以继续添加训练组");
                return;
            }
            workout.movements.add(newMovement(exercise, workout.date));
            refreshEditor();
        });
    }

    private boolean waitingForHistory() {
        if (!busy || Objects.equals(scannedTree, state.tree())) return false;
        message("正在读取训练记录，请稍后再试");
        return true;
    }

    private Training.Movement newMovement(String name, LocalDate date) {
        Training.Movement movement = new Training.Movement(name);
        Training.Movement last = previous(name, date);
        if (last != null) {
            for (Training.Set set : last.sets) movement.sets.add(set.copy());
            return movement;
        }
        Training.Set initial = new Training.Set();
        if (name.contains("自重") || name.equals("引体向上") || name.endsWith("俯卧撑")) {
            initial.mode = Training.Mode.BODY;
        }
        movement.sets.add(initial);
        return movement;
    }

    private LinearLayout movementCard(Training.Workout workout, Training.Movement movement) {
        LinearLayout card = ui.card();
        LinearLayout title = ui.row();
        ui.weight(title, ui.text(movement.name, 19, ui.text, true), 0);
        TextView delete = ui.button("移除", ui.surface, ui.secondary, () -> {
            workout.movements.remove(movement);
            refreshEditor();
        });
        delete.setContentDescription("移除动作 " + movement.name);
        ui.width(title, delete, 56);
        ui.add(card, title, 0);

        for (int i = 0; i < movement.sets.size(); i++) {
            ui.add(card, setRow(movement, movement.sets.get(i), i + 1), 8);
        }

        Training.Set lastSet = movement.sets.isEmpty() ? null : movement.sets.get(movement.sets.size() - 1);
        LinearLayout actions = ui.row();
        ui.weight(actions, secondary("+ 加一组", () -> {
            Training.Set next = lastSet == null ? new Training.Set() : lastSet.copy();
            next.reps = "";
            next.inheritedKg = true;
            movement.sets.add(next);
            focusSet = next;
            refreshEditor();
        }), 0);
        if (lastSet != null) {
            ui.weight(actions, secondary("复制上一组", () -> {
                if (lastSet.reps.trim().isEmpty()) {
                    message("请先填写上一组的次数");
                    return;
                }
                movement.sets.add(lastSet.copy());
                refreshEditor();
            }), 8);
        }
        ui.add(card, actions, 12);
        return card;
    }

    private static String describeSet(Training.Set set) {
        if (!set.mode.weighted) return set.mode.label + " × " + set.reps;
        String load = set.mode == Training.Mode.EXTERNAL ? "" : set.mode.label + " ";
        return load + set.kg + " kg × " + set.reps;
    }

    private LinearLayout setRow(Training.Movement movement, Training.Set set, int index) {
        LinearLayout container = ui.column();
        LinearLayout controls = ui.row();
        ui.width(controls, ui.text(Integer.toString(index), 14, ui.secondary, true), 24);
        TextView mode = ui.button(set.mode.label, ui.background, ui.secondary, () -> editLoad(set));
        mode.setTextSize(12);
        mode.setContentDescription("第 " + index + " 组重量类型：" + mode.getText());
        ui.weight(controls, mode, 0);
        TextView remove = ui.button("×", ui.surface, ui.secondary, () -> {
            movement.sets.remove(set);
            refreshEditor();
        });
        remove.setTextSize(19);
        remove.setContentDescription("删除第 " + index + " 组");
        ui.width(controls, remove, 48);
        ui.add(container, controls, 0);

        LinearLayout values = ui.row();
        ui.padding(values, 24, 0, 0, 0);
        if (set.mode.weighted) {
            EditText kg = ui.field("总重量 kg", set.kg, InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, false);
            kg.setContentDescription("第 " + index + " 组总重量 kg");
            Ui.watch(kg, value -> {
                set.kg = value.replace(',', '.');
                set.inheritedKg = false;
                persistDraft();
            });
            ui.weight(values, kg, 0);
        }
        EditText reps = ui.field("次数", set.reps, InputType.TYPE_CLASS_NUMBER, false);
        if (set == focusSet) focusReps = reps;
        reps.setContentDescription("第 " + index + " 组次数");
        Ui.watch(reps, value -> {
            set.reps = value;
            updateEditorCount();
            persistDraft();
        });
        ui.weight(values, reps, set.mode.weighted ? 8 : 0);
        ui.add(container, values, 4);
        return container;
    }

    private void editLoad(Training.Set set) {
        List<Training.Mode> modes = new ArrayList<>(java.util.Arrays.asList(
            Training.Mode.EXTERNAL, Training.Mode.BODY, Training.Mode.ADDED, Training.Mode.ASSISTED));
        if (set.mode == Training.Mode.UNKNOWN) modes.add(Training.Mode.UNKNOWN);
        String[] labels = modes.stream().map(mode -> mode.label).toArray(String[]::new);
        dialog().setTitle("重量类型").setSingleChoiceItems(labels, modes.indexOf(set.mode), (d, i) -> {
            d.dismiss();
            set.mode = modes.get(i);
            if (!set.mode.weighted) set.kg = "";
            refreshEditor();
        }).setNegativeButton("取消", null).show();
    }

    private Training.Movement previous(String name, LocalDate date) {
        for (Library.Entry entry : scan.entries) {
            if (!entry.workout.date.isBefore(date)) continue;
            if (isDraftSource(entry)) continue;
            for (Training.Movement movement : entry.workout.movements) {
                if (movement.name.equals(name) && !movement.sets.isEmpty()) return movement;
            }
        }
        return null;
    }

    private void updateEditorCount() {
        if (draftCount == null || draft == null) return;
        draftCount.setText(getString(R.string.editor_set_count, draft.workout.setCount()));
    }

    private void refreshEditor() {
        int position = scroll.getScrollY();
        persistDraft();
        show(Page.EDITOR);
        EditText requested = focusReps;
        focusSet = null;
        scroll.post(() -> {
            scroll.scrollTo(0, position);
            if (requested != null && requested.isAttachedToWindow()) {
                requested.requestFocus();
                getSystemService(InputMethodManager.class).showSoftInput(requested, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void persistDraft() {
        if (draft == null) return;
        cleanHistoryView = false;
        try {
            state.saveDraft(draft);
            draftWriteFailed = false;
        } catch (Exception ex) {
            if (!draftWriteFailed) message("草稿保存失败：" + errorMessage(ex));
            draftWriteFailed = true;
        }
        if (draftStatus != null) {
            draftStatus.setText(draftWriteFailed ? "草稿保存失败" : "草稿已保存");
            draftStatus.setTextColor(draftWriteFailed ? ui.alert : ui.secondary);
        }
    }

    private void preview() {
        try {
            showText("Markdown 预览", Markdown.write(draft.workout), true);
        } catch (IllegalArgumentException ex) {
            message(ex.getMessage());
        }
    }

    private void discardDraft() {
        if (busy) return;
        dialog().setTitle("放弃当前草稿？")
            .setMessage("此次填写或修改的内容将被清除。")
            .setNegativeButton("继续填写", null)
            .setPositiveButton("放弃", (d, w) -> {
                state.clearDraft();
                draft = null;
                navigate(page == Page.EDITOR ? editorReturn : Page.HOME);
            }).show();
    }

    private void leaveEditor() {
        if (cleanHistoryView) {
            cleanHistoryView = false;
            draft = null;
        }
        navigate(editorReturn);
    }

    private record SaveResult(Library.Scan scan, String warning) {}

    private void saveWorkout() {
        if (draft == null || busy) return;
        String output;
        try {
            output = Markdown.write(draft.workout);
        } catch (IllegalArgumentException ex) {
            message(ex.getMessage());
            return;
        }
        Uri tree = state.tree();
        if (tree == null) {
            pickDirectory(SAVE_DIRECTORY);
            return;
        }
        if (draft.original != null && !tree.toString().equals(draft.directory)) {
            message("请切换回原保存目录，再保存这份历史记录");
            return;
        }
        hideKeyboard();
        AppState.Draft current = draft;
        Training.Workout snapshot = Markdown.read(output);
        lockEditor(true);
        work(() -> {
            Library library = new Library(this, tree);
            library.save(snapshot, output, current.original);
            String warning = "";
            if (current.original != null && !current.original.filename.equals(snapshot.filename())) {
                try {
                    GitHubSync.recordDeletion(this, tree, current.original);
                } catch (Exception ex) {
                    warning = "已保存，原日期文件的同步状态未更新：" + errorMessage(ex);
                }
            }
            try {
                return new SaveResult(library.scan(), warning);
            } catch (Exception ex) {
                return new SaveResult(null, "训练已保存，刷新目录失败：" + errorMessage(ex));
            }
        }, result -> finishMutation(tree, result, "训练已保存"),
        ex -> {
            lockEditor(false);
            showError("保存失败，草稿已保留", ex);
        });
    }

    private void deleteWorkout() {
        if (draft == null || draft.original == null || busy) return;
        dialog().setTitle("删除这次训练？")
            .setMessage("这会删除手机目录中的 Markdown 文件。已配置 GitHub 时也会同步这次删除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除", (d, w) -> {
                Uri tree = state.tree();
                if (tree == null || !tree.toString().equals(draft.directory)) {
                    message("请切换回这份记录的原保存目录");
                    return;
                }
                Library.Entry original = draft.original;
                hideKeyboard();
                lockEditor(true);
                work(() -> {
                    Library library = new Library(this, tree);
                    library.delete(original);
                    String warning = "";
                    try {
                        GitHubSync.recordDeletion(this, tree, original);
                    } catch (Exception ex) {
                        warning = "本地已删除，同步状态更新失败：" + errorMessage(ex);
                    }
                    try {
                        return new SaveResult(library.scan(), warning);
                    } catch (Exception ex) {
                        return new SaveResult(null, "本地已删除，刷新目录失败：" + errorMessage(ex));
                    }
                }, result -> finishMutation(tree, result, "已删除训练"), ex -> {
                    lockEditor(false);
                    showError("删除失败", ex);
                });
            }).show();
    }

    private void finishMutation(Uri tree, SaveResult result, String message) {
        lockEditor(false);
        state.clearDraft();
        draft = null;
        cleanHistoryView = false;
        draftWriteFailed = false;
        if (result.scan != null) {
            scannedTree = tree;
            scan = result.scan;
            scanError = "";
            updateCatalog(scan.entries);
        }
        SyncJob.schedule(this);
        Page destination = editorReturn == Page.SETTINGS ? Page.HOME : editorReturn;
        navigate(destination);
        message(result.warning.isEmpty() ? message : result.warning);
    }

    private void lockEditor(boolean locked) {
        editingLocked = locked;
        setChildrenEnabled(root, !locked);
        if (draftStatus != null) draftStatus.setText(locked ? "正在写入 Markdown…" :
            draftWriteFailed ? "草稿保存失败" : "草稿已保存");
    }

    private void setChildrenEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) setChildrenEnabled(group.getChildAt(i), enabled);
        }
    }

    private void chooseDate(LocalDate date, Consumer<LocalDate> result) {
        if (getCurrentFocus() instanceof EditText) hideKeyboard();
        int theme = ui.dark ? R.style.AppDialog : R.style.AppDialogLight;
        new DatePickerDialog(this, theme, (picker, y, m, d) -> result.accept(LocalDate.of(y, m + 1, d)),
            date.getYear(), date.getMonthValue() - 1, date.getDayOfMonth()).show();
    }

    private void chooseCategory(String current, Consumer<String> result) {
        String[] labels = {"上肢", "下肢", "胸部", "背部", "全身", "自定义", "清空类别"};
        dialog().setTitle("训练类别").setItems(labels, (d, index) -> {
            if (index < CATEGORIES.length) result.accept(CATEGORIES[index]);
            else if (index == CATEGORIES.length) {
                askText("自定义类别", "类别名称", current, value -> result.accept(Training.singleLine(value)));
            } else result.accept("");
        }).setNegativeButton("取消", null).show();
    }

    private void templates() {
        title("训练模板", "把常做的动作按训练顺序放在一起。");
        LinearLayout shortcuts = ui.row();
        ui.weight(shortcuts, primary("+ 新建模板", () -> editTemplate(null)), 0);
        ui.weight(shortcuts, secondary("动作管理", () -> show(Page.EXERCISES)), 8);
        ui.add(body, shortcuts, 16);

        if (state.templates.isEmpty()) {
            LinearLayout empty = ui.card();
            ui.add(empty, ui.text("还没有训练模板", 17, ui.text, true), 0);
            ui.add(empty, ui.text("你也可以直接开始自由训练。", 14, ui.secondary, false), 6);
            ui.add(body, empty, 17);
        }
        for (Training.Template template : state.templates.values()) {
            LinearLayout card = ui.card();
            ui.add(card, ui.text(template.name, 20, ui.text, true), 0);
            ui.add(card, ui.text(String.join("  ·  ", template.exercises), 14, ui.secondary, false), 6);
            LinearLayout actions = ui.row();
            ui.weight(actions, secondary("开始训练", () -> newWorkout(template)), 0);
            ui.weight(actions, ui.button("编辑", ui.surface, ui.text, () -> editTemplate(template)), 8);
            ui.add(card, actions, 12);
            ui.add(body, card, 13);
        }
    }

    private void editTemplate(Training.Template existing) {
        Training.Template temp = new Training.Template(existing == null ? UUID.randomUUID() : existing.id);
        if (existing != null) {
            temp.name = existing.name;
            temp.category = existing.category;
            temp.exercises.addAll(existing.exercises);
        }
        renderTemplate(temp, existing != null);
    }

    private void renderTemplate(Training.Template temp, boolean existing) {
        show(Page.TEMPLATE_EDIT);
        internalHeader(existing ? "编辑模板" : "新建模板", () -> show(Page.TEMPLATES));
        EditText name = ui.field("模板名称", temp.name, TEXT, false);
        name.setContentDescription("模板名称");
        Ui.watch(name, value -> temp.name = value);
        ui.add(body, name, 16);
        ui.add(body, secondary(temp.category.isEmpty() ? "选择训练类别" : "类别  " + temp.category,
            () -> chooseCategory(temp.category, value -> {
                temp.category = value;
                renderTemplate(temp, existing);
            })), 8);
        section("动作顺序", 20);
        for (int i = 0; i < temp.exercises.size(); i++) {
            int index = i;
            String exercise = temp.exercises.get(i);
            LinearLayout row = ui.row();
            ui.weight(row, ui.text((i + 1) + "  " + exercise, 16, ui.text, true), 0);
            if (i > 0) {
                TextView up = secondary("↑", () -> moveTemplate(temp, existing, index, -1));
                up.setContentDescription("上移动作 " + exercise);
                ui.width(row, up, 48);
            }
            if (i < temp.exercises.size() - 1) {
                TextView down = secondary("↓", () -> moveTemplate(temp, existing, index, 1));
                down.setContentDescription("下移动作 " + exercise);
                ui.width(row, down, 48);
            }
            TextView remove = ui.button("×", ui.surface, ui.secondary, () -> {
                temp.exercises.remove(index);
                renderTemplate(temp, existing);
            });
            remove.setContentDescription("移除动作 " + exercise);
            ui.width(row, remove, 48);
            ui.add(body, row, 7);
        }
        ui.add(body, secondary("+ 添加动作", () -> pickExercise(exercise -> {
            if (temp.exercises.contains(exercise)) {
                message("这个动作已在模板中");
                return;
            }
            temp.exercises.add(exercise);
            renderTemplate(temp, existing);
        })), 12);
        if (existing) {
            ui.add(body, ui.button("删除模板", ui.surface, ui.alert, () -> dialog().setTitle("删除这个模板？")
                .setMessage(temp.name)
                .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                    Training.Template removed = state.templates.remove(temp.id);
                    if (saveCatalog()) show(Page.TEMPLATES);
                    else state.templates.put(temp.id, removed);
                }).show()), 16);
        }
        LinearLayout bar = footer();
        ui.weight(bar, primary("保存模板", () -> {
            temp.name = Training.singleLine(temp.name);
            if (temp.name.isEmpty() || temp.exercises.isEmpty()) {
                message("请填写模板名称并添加至少一个动作");
                return;
            }
            Training.Template old = state.templates.put(temp.id, temp);
            if (saveCatalog()) show(Page.TEMPLATES);
            else if (old == null) state.templates.remove(temp.id);
            else state.templates.put(temp.id, old);
        }), 0);
    }

    private void moveTemplate(Training.Template temp, boolean existing, int index, int delta) {
        java.util.Collections.swap(temp.exercises, index, index + delta);
        renderTemplate(temp, existing);
    }

    private void exercises() {
        internalHeader("动作管理", () -> show(Page.TEMPLATES));
        ui.add(body, primary("+ 新建动作", () -> editExercise(null, "", exerciseManager.category(), item -> {})), 15);
        exerciseManager = new ExerciseBrowser(body, true,
            item -> editExercise(item, item, state.exerciseCategories.getOrDefault(item, ""), saved -> {}));
    }

    private Set<String> exerciseNames() {
        Set<String> names = new TreeSet<>(state.exercises);
        names.addAll(state.exerciseCategories.keySet());
        names.addAll(ExerciseOrder.read(state.prefs, ""));
        for (Training.Template template : state.templates.values()) names.addAll(template.exercises);
        return names;
    }

    private List<String> exerciseCategoryOptions() {
        Set<String> custom = new TreeSet<>(state.exerciseCategories.values());
        custom.remove("");
        custom.removeAll(ExerciseCategories.BUILT_IN);
        List<String> categories = new ArrayList<>(ExerciseCategories.BUILT_IN);
        categories.addAll(custom);
        return categories;
    }

    private final class ExerciseBrowser {
        private final EditText filter;
        private final HorizontalScrollView tabs;
        private final LinearLayout tabRow;
        private final LinearLayout list;
        private final boolean manage;
        private final Consumer<String> select;
        private String selected = ExerciseCategories.ALL;

        ExerciseBrowser(LinearLayout panel, boolean manage, Consumer<String> select) {
            this.manage = manage;
            this.select = select;
            filter = ui.field("搜索动作名称", "", TEXT, false);
            filter.setContentDescription("搜索动作名称");
            ui.add(panel, filter, 9);
            tabs = new HorizontalScrollView(MainActivity.this);
            tabs.setHorizontalScrollBarEnabled(false);
            tabRow = ui.row();
            tabs.addView(tabRow);
            ui.add(panel, tabs, 8);
            list = ui.column();
            if (manage) {
                ui.add(panel, list, 3);
            } else {
                ScrollView results = new ScrollView(MainActivity.this);
                results.addView(list);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(246), 1);
                params.topMargin = ui.dp(4);
                panel.addView(results, params);
            }
            Ui.watch(filter, value -> {
                renderList();
                scrollToFirstResult();
            });
            refresh();
        }

        String category() {
            return selected.equals(ExerciseCategories.ALL) || selected.equals(ExerciseCategories.UNCATEGORIZED)
                ? "" : selected;
        }

        void refresh() {
            List<String> categories = exerciseCategoryOptions();
            categories.add(0, ExerciseCategories.ALL);
            categories.add(ExerciseCategories.UNCATEGORIZED);
            if (!categories.contains(selected)) selected = ExerciseCategories.ALL;

            int position = tabs.getScrollX();
            tabRow.removeAllViews();
            for (String category : categories) {
                boolean active = category.equals(selected);
                TextView tab = active ? primary(category, () -> selectTab(category))
                    : secondary(category, () -> selectTab(category));
                tab.setSelected(active);
                if (tabRow.getChildCount() > 0) {
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    params.leftMargin = ui.dp(6);
                    tabRow.addView(tab, params);
                } else {
                    tabRow.addView(tab);
                }
            }
            tabs.post(() -> tabs.scrollTo(position, 0));
            renderList();
        }

        private void selectTab(String category) {
            if (category.equals(selected)) return;
            selected = category;
            refresh();
            scrollToFirstResult();
        }

        private void scrollToFirstResult() {
            if (list.getParent() instanceof ScrollView results) results.scrollTo(0, 0);
        }

        private List<String> orderedNames() {
            List<String> names = new ArrayList<>(exerciseNames());
            if (selected.equals(ExerciseCategories.ALL)) return names;
            String category = category();
            names.removeIf(name -> !category.equals(state.exerciseCategories.getOrDefault(name, "")));
            return state.orderedExercises(category, names);
        }

        private void reorder(String item) {
            List<String> names = orderedNames();
            int current = names.indexOf(item);
            if (current < 0 || names.size() < 2) return;
            if (getCurrentFocus() instanceof EditText) hideKeyboard();
            String category = category();
            String[] positions = new String[names.size()];
            for (int i = 0; i < positions.length; i++) {
                positions[i] = "第 " + (i + 1) + " 位  ·  " + names.get(i);
            }
            dialog().setTitle("移动「" + item + "」到").setSingleChoiceItems(positions, current, (d, index) -> {
                d.dismiss();
                if (index == current) return;
                try {
                    synchronized (ExerciseOrder.class) {
                        if (!names.equals(orderedNames())) {
                            message("分类中的动作已更新，请重新排序");
                            return;
                        }
                        names.remove(current);
                        names.add(index, item);
                        ExerciseOrder.save(state.prefs, category, names);
                    }
                    SyncJob.schedule(MainActivity.this);
                    message("已移到第 " + (index + 1) + " 位");
                } catch (IOException ex) {
                    message(errorMessage(ex));
                }
            }).setNegativeButton("取消", null).show();
        }

        private void renderList() {
            String term = filter.getText().toString().trim().toLowerCase(Locale.ROOT);
            List<String> names = orderedNames();
            boolean canReorder = manage && !selected.equals(ExerciseCategories.ALL) && names.size() > 1;
            list.removeAllViews();
            for (String item : names) {
                if (!item.toLowerCase(Locale.ROOT).contains(term)) continue;
                if (manage) {
                    String category = state.exerciseCategories.getOrDefault(item, "");
                    String label = category.isEmpty() ? ExerciseCategories.UNCATEGORIZED : category;
                    LinearLayout card = ui.card();
                    LinearLayout row = ui.row();
                    LinearLayout details = ui.column();
                    ui.add(details, ui.text(item, 17, ui.text, true), 0);
                    ui.add(details, ui.text(label, 13, ui.secondary, false), 4);
                    ui.weight(row, details, 0);
                    if (canReorder) {
                        TextView sort = ui.button("排序", ui.surface, ui.accent, () -> reorder(item));
                        sort.setContentDescription("调整动作顺序 " + item);
                        ui.width(row, sort, 56);
                    }
                    TextView edit = ui.button("编辑", ui.surface, ui.accent, () -> select.accept(item));
                    edit.setContentDescription("编辑动作 " + item);
                    LinearLayout.LayoutParams editSize = new LinearLayout.LayoutParams(
                        ui.dp(56), ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (canReorder) editSize.leftMargin = ui.dp(6);
                    row.addView(edit, editSize);
                    ui.add(card, row, 0);
                    ui.add(list, card, 9);
                } else {
                    ui.add(list, ui.button(item, ui.surface, ui.text, () -> select.accept(item)), 5);
                }
            }
            if (list.getChildCount() == 0) ui.add(list, ui.text("未找到动作", 14, ui.secondary, false), 10);
        }
    }

    private void pickExercise(Consumer<String> selection) {
        hideKeyboard();
        LinearLayout panel = ui.column();
        ui.padding(panel, 18, 4, 18, 0);
        panel.setFocusableInTouchMode(true);
        AlertDialog picker = dialog().setTitle("添加训练动作").setView(panel)
            .setNegativeButton("取消", null)
            .setNeutralButton("+ 新建动作", null).create();
        ExerciseBrowser browser = new ExerciseBrowser(panel, false, item -> {
            picker.dismiss();
            selection.accept(item);
        });
        exercisePicker = browser;
        picker.setOnDismissListener(d -> exercisePicker = null);
        panel.requestFocus();
        picker.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        picker.show();
        picker.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            picker.dismiss();
            editExercise(null, browser.filter.getText().toString(), browser.category(), selection);
        });
    }

    private void editExercise(String before, String initial, String initialCategory, Consumer<String> result) {
        LinearLayout panel = ui.column();
        ui.padding(panel, 18, 4, 18, 8);
        panel.setFocusableInTouchMode(true);
        ui.add(panel, ui.text("动作名称", 13, ui.secondary, true), 8);
        EditText field = ui.field("动作名称", initial, TEXT, false);
        field.setContentDescription("动作名称");
        ui.add(panel, field, 4);
        ui.add(panel, ui.text("动作分类", 13, ui.secondary, true), 10);
        String[] category = {initialCategory};
        TextView choice = secondary(initialCategory.isEmpty() ? ExerciseCategories.UNCATEGORIZED : initialCategory,
            () -> {});
        choice.setOnClickListener(v -> chooseExerciseCategory(category[0], value -> {
            category[0] = value;
            choice.setText(value.isEmpty() ? ExerciseCategories.UNCATEGORIZED : value);
        }));
        ui.add(panel, choice, 4);
        AlertDialog editor = dialog().setTitle(before == null ? "新建动作" : "编辑动作").setView(panel)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        panel.requestFocus();
        editor.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        editor.show();
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = Training.singleLine(field.getText().toString());
            if (name.isEmpty()) {
                message("请输入动作名称");
                return;
            }
            if (!saveExercise(before, name, category[0])) return;
            editor.dismiss();
            result.accept(name);
        });
    }

    private void chooseExerciseCategory(String selected, Consumer<String> result) {
        List<String> options = exerciseCategoryOptions();
        options.add(ExerciseCategories.UNCATEGORIZED);
        String active = selected.isEmpty() ? ExerciseCategories.UNCATEGORIZED : selected;
        dialog().setTitle("动作分类").setSingleChoiceItems(options.toArray(new String[0]), options.indexOf(active),
            (d, i) -> {
                d.dismiss();
                String label = options.get(i);
                result.accept(label.equals(ExerciseCategories.UNCATEGORIZED) ? "" : label);
            }).setNegativeButton("取消", null)
            .setNeutralButton("新建分类", (d, w) -> askText("新建分类", "分类名称", "", value -> {
                String category = Training.singleLine(value);
                if (category.isEmpty() || !ExerciseCategories.validCategory(category)) {
                    message("请输入有效的分类名称");
                    return;
                }
                result.accept(category);
            })).show();
    }

    private boolean saveExercise(String before, String name, String category) {
        boolean renamed = before != null && !before.equals(name);
        synchronized (ExerciseCategories.class) {
            boolean renameApplied = false;
            boolean wasInCatalog = false;
            try {
                state.loadExerciseCategories();
                if (!name.equals(before) && exerciseNames().contains(name)) {
                    message("已有同名动作");
                    return false;
                }
                Map<String, String> categories = new TreeMap<>(state.exerciseCategories);
                if (renamed) {
                    wasInCatalog = state.exercises.remove(before);
                    categories.remove(before);
                    for (Training.Template template : state.templates.values()) {
                        java.util.Collections.replaceAll(template.exercises, before, name);
                    }
                    renameApplied = true;
                }
                categories.put(name, category);
                state.persistCatalog(categories, before, name);
            } catch (Exception ex) {
                if (renameApplied) {
                    if (wasInCatalog) state.exercises.add(before);
                    for (Training.Template template : state.templates.values()) {
                        java.util.Collections.replaceAll(template.exercises, name, before);
                    }
                }
                message("动作保存失败：" + errorMessage(ex));
                return false;
            }
        }
        if (renamed && draft != null) {
            for (Training.Movement movement : draft.workout.movements) {
                if (movement.name.equals(before)) movement.name = name;
            }
            persistDraft();
        }
        SyncJob.schedule(this);
        return true;
    }

    private boolean saveCatalog() {
        try {
            state.persistCatalog();
            return true;
        } catch (Exception ex) {
            message("动作和模板保存失败：" + errorMessage(ex));
            return false;
        }
    }

    private void settings() {
        title("设置", "");
        LinearLayout files = ui.card();
        ui.add(files, ui.text("本地 Markdown", 19, ui.text, true), 0);
        String directory = state.prefs.getString("directory_title", "尚未选择保存目录");
        ui.add(files, ui.text(directory, 14, ui.secondary, false), 6);
        ui.add(files, secondary("选择保存目录", () -> pickDirectory(DIRECTORY)), 13);
        ui.add(files, ui.button("导入 Markdown 笔记", ui.surface, ui.accent, this::pickImport), 8);
        ui.add(body, files, 16);

        LinearLayout git = ui.card();
        ui.add(git, ui.text("GitHub 同步", 19, ui.text, true), 0);
        String repo = state.prefs.getString("github_repo", "");
        ui.add(git, ui.text(repo.isEmpty() ? "尚未配置仓库" : repo, 15, ui.text, false), 6);
        syncStatus = ui.text(state.prefs.getString("github_status", "尚未同步"), 14, ui.secondary, false);
        ui.add(git, syncStatus, 5);
        LinearLayout actions = ui.row();
        ui.weight(actions, secondary("配置 GitHub", this::githubSettings), 0);
        ui.weight(actions, ui.button("立即同步", ui.surface, ui.accent, this::manualSync), 8);
        ui.add(git, actions, 13);
        ui.add(body, git, 13);

        LinearLayout appearance = ui.card();
        ui.add(appearance, ui.text("外观", 19, ui.text, true), 0);
        String theme = state.prefs.getString("theme", "系统");
        ui.add(appearance, secondary("深色模式  ·  " + theme, this::themeSettings), 10);
        ui.add(body, appearance, 13);
    }

    private void themeSettings() {
        String[] options = {"系统", "浅色", "深色"};
        int selected = java.util.Arrays.asList(options).indexOf(state.prefs.getString("theme", "系统"));
        dialog().setTitle("深色模式").setSingleChoiceItems(options, selected, (d, i) -> {
            d.dismiss();
            state.prefs.edit().putString("theme", options[i]).apply();
            applyTheme();
            show(Page.SETTINGS);
        }).setNegativeButton("取消", null).show();
    }

    private void githubSettings() {
        LinearLayout panel = ui.column();
        ui.padding(panel, 18, 4, 18, 12);
        EditText repo = configField(panel, "仓库（所有者/仓库名）", "github_repo", TEXT);
        EditText branch = configField(panel, "分支（留空使用默认分支）", "github_branch", TEXT);
        EditText folder = configField(panel, "仓库内目录（留空使用根目录）", "github_folder", TEXT);
        EditText token = configField(panel, "个人访问令牌", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        boolean existing = state.prefs.contains("github_encrypted_token");
        if (existing) token.setHint("已保存令牌，留空保留");
        Switch auto = new Switch(this);
        auto.setText("有网络时自动同步");
        auto.setTextColor(ui.text);
        auto.setMinHeight(ui.dp(48));
        auto.setChecked(state.prefs.getBoolean("github_auto", false));
        ui.add(panel, auto, 4);
        ui.add(panel, ui.text("训练记录只可同步到私有仓库。请授予 Contents 读写权限。", 13, ui.secondary, false), 3);
        ScrollView container = new ScrollView(this);
        container.addView(panel);
        AlertDialog builder = dialog().setTitle("配置 GitHub").setView(container)
            .setNegativeButton("取消", null).setPositiveButton("保存", null)
            .setNeutralButton(existing ? "清除令牌" : null, (d, w) -> dialog().setTitle("清除已保存的令牌？")
                .setNegativeButton("取消", null).setPositiveButton("清除", (dd, ww) -> {
                    try {
                        SharedPreferences.Editor edit = state.prefs.edit().putString("github_status", "尚未同步");
                        Credentials.put(edit, "");
                        if (!edit.commit()) throw new IOException("无法保存同步配置");
                        SyncJob.schedule(this);
                        show(Page.SETTINGS);
                    } catch (Exception ex) {
                        showError("令牌清除失败", ex);
                    }
                }).show()).create();
        builder.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        builder.show();
        builder.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String access = token.getText().toString().trim();
            GitHubSync.Config config = new GitHubSync.Config(repo.getText().toString().trim(),
                branch.getText().toString().trim(), folder.getText().toString().trim(), access);
            try {
                config.validate();
                if (access.isEmpty() && !existing) throw new IllegalArgumentException("请填写个人访问令牌");
                SharedPreferences.Editor edit = state.prefs.edit()
                    .putString("github_repo", config.repository).putString("github_branch", config.branch)
                    .putString("github_folder", config.folder).putBoolean("github_auto", auto.isChecked())
                    .putString("github_status", auto.isChecked() ? "等待网络同步" : "尚未同步");
                if (!access.isEmpty()) Credentials.put(edit, access);
                if (!edit.commit()) throw new IOException("无法保存同步配置");
                builder.dismiss();
                SyncJob.schedule(this);
                show(Page.SETTINGS);
            } catch (Exception ex) {
                message(errorMessage(ex));
            }
        });
    }

    private EditText configField(LinearLayout panel, String label, String key, int input) {
        ui.add(panel, ui.text(label, 13, ui.secondary, true), 8);
        EditText field = ui.field(label, key.isEmpty() ? "" : state.prefs.getString(key, ""), input, false);
        field.setContentDescription(label);
        ui.add(panel, field, 4);
        return field;
    }

    private void manualSync() {
        if (busy) return;
        state.prefs.edit().putString("github_status", "正在同步…").apply();
        work(() -> GitHubSync.run(this), result -> {
            state.prefs.edit().putString("github_status", result).apply();
            message(result);
        }, ex -> {
            state.prefs.edit().putString("github_status", "同步失败：" + errorMessage(ex)).apply();
            showError("GitHub 同步失败", ex);
            SyncJob.schedule(this);
        });
    }

    private void pickDirectory(int request) {
        if (busy) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(picker, request);
    }

    private void pickImport() {
        if (busy) return;
        if (state.tree() == null) {
            dialog().setTitle("先选择保存目录").setMessage("导入的训练将保存为独立的 Markdown 文件。")
                .setPositiveButton("选择目录", (d, w) -> pickDirectory(IMPORT_DIRECTORY))
                .setNegativeButton("取消", null).show();
            return;
        }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(picker, IMPORT);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || state == null) return;
        if (requestCode == IMPORT) {
            List<Uri> files = new ArrayList<>();
            ClipData items = data.getClipData();
            if (items != null) {
                for (int i = 0; i < items.getItemCount(); i++) files.add(items.getItemAt(i).getUri());
            } else if (data.getData() != null) files.add(data.getData());
            if (!files.isEmpty()) importFiles(files);
            return;
        }
        Uri tree = data.getData();
        if (tree == null) return;
        try {
            int permissions = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            if ((data.getFlags() & permissions) != permissions) throw new IOException("目录没有读写权限");
            getContentResolver().takePersistableUriPermission(tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            String name = new Library(this, tree).title();
            if (!state.prefs.edit().putString("directory", tree.toString()).putString("directory_title", name).commit()) {
                throw new IOException("无法保存目录设置");
            }
            if (!tree.equals(scannedTree)) {
                scan = new Library.Scan();
                scanError = "";
            }
            if (requestCode == SAVE_DIRECTORY) saveWorkout();
            else if (requestCode == IMPORT_DIRECTORY) pickImport();
            else {
                show(page);
                reload(true);
                SyncJob.schedule(this);
            }
        } catch (Exception ex) {
            showError("无法选择保存目录", ex);
        }
    }

    private record ImportResult(Library.Scan scan, String summary) {}

    private void importFiles(List<Uri> files) {
        Uri tree = state.tree();
        if (tree == null || busy) return;
        message("正在导入 Markdown…");
        work(() -> {
            Library library = new Library(this, tree);
            Map<LocalDate, Training.Workout> existing = new HashMap<>();
            Library.Scan current = library.scan();
            for (Library.Entry entry : current.entries) {
                existing.put(entry.workout.date, entry.workout);
            }
            List<String> problems = new ArrayList<>();
            int imported = 0;
            int skipped = 0;
            for (Uri file : files) {
                String filename = Library.displayName(getContentResolver(), file);
                List<Training.Workout> workouts;
                try {
                    String content = Library.read(getContentResolver(), file);
                    workouts = Markdown.readImport(content);
                    if (workouts.isEmpty()) throw new IllegalArgumentException("没有找到支持格式的训练记录");
                } catch (Exception ex) {
                    problems.add(filename + "：" + errorMessage(ex));
                    continue;
                }
                for (Training.Workout workout : workouts) {
                    try {
                        String output = Markdown.write(workout);
                        if (current.duplicates.contains(workout.filename())) {
                            throw new IOException("当天有多份训练文件，请先处理同日记录");
                        }
                        Training.Workout sameDay = existing.get(workout.date);
                        if (sameDay != null) {
                            if (!output.equals(Markdown.write(sameDay))) {
                                throw new IOException("当天已有训练记录，已保留原文件");
                            }
                            skipped++;
                            continue;
                        }
                        library.save(workout, output, null);
                        existing.put(workout.date, workout);
                        imported++;
                    } catch (Exception ex) {
                        problems.add(filename + " " + workout.date + "：" + errorMessage(ex));
                    }
                }
            }
            String summary = "已导入 " + imported + " 次训练，跳过 " + skipped + " 条已有记录。";
            if (!problems.isEmpty()) summary += "\n\n" + String.join("\n", problems);
            Library.Scan refreshed;
            try {
                refreshed = library.scan();
            } catch (Exception ex) {
                refreshed = null;
                summary += "\n\n刷新目录失败：" + errorMessage(ex);
            }
            return new ImportResult(refreshed, summary);
        }, result -> {
            if (result.scan != null) {
                scannedTree = tree;
                scan = result.scan;
                scanError = "";
                updateCatalog(scan.entries);
            }
            SyncJob.schedule(this);
            showText("导入结果", result.summary, false);
        }, ex -> showError("导入失败", ex));
    }

    private void askText(String title, String hint, String initial, Consumer<String> result) {
        LinearLayout wrap = ui.column();
        ui.padding(wrap, 20, 6, 20, 4);
        EditText field = ui.field(hint, initial, TEXT, false);
        field.setContentDescription(hint);
        field.setSelectAllOnFocus(!initial.isEmpty());
        ui.add(wrap, field, 8);
        AlertDialog prompt = dialog().setTitle(title).setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定", (d, w) -> result.accept(field.getText().toString())).create();
        field.requestFocus();
        prompt.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        prompt.show();
    }

    private void showText(String title, String content, boolean monospace) {
        dialog().setTitle(title).setView(scrollableText(content, monospace))
            .setPositiveButton("关闭", null).show();
    }

    private ScrollView scrollableText(String content, boolean monospace) {
        ScrollView container = new ScrollView(this);
        TextView text = ui.text(content, 14, ui.text, false);
        if (monospace) text.setTypeface(android.graphics.Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        ui.padding(text, 20, 12, 20, 18);
        container.addView(text);
        return container;
    }

    private void showError(String title, Exception ex) {
        dialog().setTitle(title).setMessage(errorMessage(ex)).setPositiveButton("确定", null).show();
    }

    static String errorMessage(Exception ex) {
        if (ex instanceof SecurityException) return "目录访问权限已变更，请重新选择保存目录";
        if (ex instanceof java.net.UnknownHostException || ex instanceof java.net.SocketTimeoutException
            || ex instanceof java.net.ConnectException) return "网络不可用或连接超时";
        String message = ex.getMessage();
        return message == null || message.trim().isEmpty() ? "操作失败" : message;
    }

    private void message(String value) {
        if (!isFinishing()) Toast.makeText(this, value, Toast.LENGTH_LONG).show();
    }

    private void hideKeyboard() {
        View view = getCurrentFocus();
        if (view == null) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(view.getWindowToken(), 0);
        view.clearFocus();
        root.requestFocus();
    }

    private <T> void work(Callable<T> action, Consumer<T> success, Consumer<Exception> failure) {
        if (busy) return;
        busy = true;
        IO.execute(() -> {
            try {
                T result = action.call();
                runOnUiThread(() -> {
                    busy = false;
                    if (!isDestroyed() && !isFinishing()) success.accept(result);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    busy = false;
                    if (!isDestroyed() && !isFinishing()) failure.accept(ex);
                });
            }
        });
    }
}
