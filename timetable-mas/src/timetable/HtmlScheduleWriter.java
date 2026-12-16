package timetable;

import timetable.model.DataSet;
import timetable.model.Entities.*;
import timetable.model.Objective;
import timetable.model.TimeGrid;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static timetable.ScheduleWriter.byOwner;
import static timetable.ScheduleWriter.groupsOf;

/** Самодостаточный HTML: стили, сценарий и данные работают при открытии локального файла. */
final class HtmlScheduleWriter {
    private static final Locale RU = Locale.forLanguageTag("ru-RU");

    private HtmlScheduleWriter() {}

    static void write(DataSet ds, Map<String, Placement> placements, Map<String, String> unplaced, Objective objective,
                      List<String> problems, List<String> incidents, ScheduleFeed.Consultations consultations,
                      ScheduleFeed.Consultations before, List<ParallelRound> rounds, File file, boolean baseline) throws IOException {
        StringBuilder html = new StringBuilder();
        html.append("<!doctype html><html lang=\"ru\"><head><meta charset=\"utf-8\">")
            .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
            .append("<title>Учебное расписание</title><style>\n").append(asset("schedule.css"))
            .append("</style></head><body><a class=\"skip\" href=\"#schedule\">К расписанию</a>");
        header(html, !incidents.isEmpty(), consultations != null, !rounds.isEmpty());
        html.append("<main class=\"container\">");
        summary(html, ds, placements.size(), unplaced.size(), problems.size(), baseline);
        if (!baseline) incidentPanel(html, ds);
        html.append("<section id=\"schedule\" aria-label=\"Просмотр расписания\">");
        filters(html, ds);
        for (char kind : new char[]{'g', 't', 'r'}) {
            for (Map.Entry<String, Map<Integer, Task>> entry : byOwner(ds, placements, kind).entrySet())
                owner(html, ds, placements, kind, entry.getKey(), entry.getValue(), consultations);
        }
        html.append("</section>");
        if (consultations != null) consultations(html, ds, consultations, before);
        quality(html, ds, objective, problems, unplaced, incidents);
        if (!rounds.isEmpty()) agents(html, ds, rounds);
        html.append("<footer class=\"page-footer\"><span>Сформировано ").append(esc(ScheduleWriter.now())).append("</span><div>")
            .append("<a href=\"schedule.txt\">Расписание TXT</a><a href=\"assignments.csv\" download>Скачать CSV</a>")
            .append("</div></footer></main><script>\n").append(asset("schedule.js")).append("</script></body></html>");
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            writer.write(html.toString());
        }
    }

    private static void header(StringBuilder html, boolean hasIncidents, boolean hasConsultations, boolean hasRounds) {
        html.append("<header class=\"page-header\"><div class=\"container header-inner\">")
            .append("<a class=\"brand\" href=\"#schedule\">Расписание</a>")
            .append("<nav class=\"jump-links\" aria-label=\"Разделы страницы\">");
        if (hasConsultations) html.append("<a href=\"#consultations\">Консультации</a>");
        html.append("<a href=\"#quality\">Качество</a>");
        if (hasRounds) html.append("<a href=\"#agents\">Работа агентов</a>");
        if (hasIncidents) html.append("<a href=\"#changes\">Изменения</a>");
        html.append("</nav><button class=\"button button-print\" id=\"print\" type=\"button\" hidden>Печать</button>")
            .append("</div></header>");
    }

    private static void agents(StringBuilder html, DataSet ds, List<ParallelRound> rounds) {
        html.append("<section id=\"agents\" aria-labelledby=\"agents-heading\">")
            .append("<div class=\"quality-heading\"><h2 id=\"agents-heading\">Работа агентов</h2>")
            .append("<p>После подтверждения готовности диспетчер отправляет один START всем группам. ")
            .append("Перекрытие полос показывает одновременные переговоры на разных потоках JADE.</p>")
            .append("<a href=\"parallelism.csv\" download>Скачать интервалы и номера потоков (CSV)</a></div>");
        for (ParallelRound round : rounds) {
            html.append("<details class=\"disclosure agent-round\"").append(round.number == 1 ? " open" : "")
                .append("><summary>").append(round.number).append(". ").append(round.label())
                .append(" · одновременно ").append(round.peak()).append(" из ").append(round.activities.size())
                .append(" · F = ").append(String.format(RU, "%.2f", round.penalty)).append("</summary>");
            Map<String, List<ParallelRound.Activity>> processes = new LinkedHashMap<>();
            for (ParallelRound.Activity a : round.activities)
                processes.computeIfAbsent(a.clock, clock -> new ArrayList<>()).add(a);
            int process = 0;
            for (List<ParallelRound.Activity> activities : processes.values()) {
                if (processes.size() > 1) html.append("<p>JVM ").append(++process).append("</p>");
                long first = activities.stream().mapToLong(a -> a.start).min().getAsLong();
                long span = activities.stream().mapToLong(a -> a.end).max().getAsLong() - first;
                html.append("<div class=\"table-scroll\"><table class=\"agent-table\"><thead><tr>")
                    .append("<th>Группа</th><th>Поток JADE</th><th>Интервал, мс</th><th>Отказы брони</th>")
                    .append("</tr></thead><tbody>");
                for (ParallelRound.Activity a : activities) {
                    long start = a.start - first, end = a.end - first;
                    double scale = 100.0 / Math.max(1, span);
                    html.append("<tr><th scope=\"row\">").append(esc(ds.groupName(a.group))).append("</th><td>")
                        .append(a.thread).append("</td><td><span class=\"agent-track\" aria-hidden=\"true\"><span style=\"")
                        .append(String.format(Locale.ROOT, "left:%.4f%%;width:%.4f%%", start * scale, (end - start) * scale))
                        .append("\"></span></span>")
                        .append(String.format(RU, "%.1f–%.1f", start / 1e6, end / 1e6))
                        .append("</td><td>").append(a.bookingFailures).append("</td></tr>");
                }
                html.append("</tbody></table></div>");
            }
            html.append("</details>");
        }
        html.append("</section>");
    }

    private static void summary(StringBuilder html, DataSet ds, int placed, int unplaced, int problems, boolean baseline) {
        html.append("<section class=\"overview\" aria-labelledby=\"page-title\"><div>")
            .append("<h1 id=\"page-title\">Учебное расписание</h1><p class=\"overview-meta\">")
            .append(ds.grid.days() == 1 ? TimeGrid.DAY_NAMES[0] : "Понедельник — " + TimeGrid.DAY_NAMES[ds.grid.days() - 1].toLowerCase(RU))
            .append(" <span aria-hidden=\"true\">·</span> ").append(ds.grid.pairs()).append(' ')
            .append(word(ds.grid.pairs(), "пара", "пары", "пар")).append(" в день</p></div>")
            .append("<ul class=\"overview-stats\"><li>Назначено <strong>").append(placed).append(" из ")
            .append(ds.tasks.size()).append("</strong> занятий</li>");
        if (unplaced > 0) html.append("<li><a href=\"#unplaced\">Не назначено ").append(unplaced).append("</a></li>");
        html.append("<li><a href=\"#quality\" class=\"")
            .append(problems == 0 ? "check-ok" : "check-alert").append("\">")
            .append(problems == 0 ? "Без нарушений" : problems + " " + word(problems, "нарушение", "нарушения", "нарушений"))
            .append("</a></li></ul><nav class=\"versions\" aria-label=\"Версия расписания\">");
        version(html, "До сбоев", "baseline/schedule.html", baseline);
        version(html, "Результат", "../schedule.html", !baseline);
        html.append("</nav></section>");
    }

    private static void version(StringBuilder html, String label, String path, boolean active) {
        if (active) html.append("<span aria-current=\"page\">").append(label).append("</span>");
        else html.append("<a data-version href=\"").append(path).append("\">").append(label).append("</a>");
    }

    /** Форма незапланированной ситуации. Видна, только когда страницу отдаёт работающий сервер расписания. */
    private static void incidentPanel(StringBuilder html, DataSet ds) {
        html.append("<section class=\"incident-panel\" id=\"incident\" hidden aria-labelledby=\"incident-heading\">")
            .append("<div class=\"quality-heading\"><h2 id=\"incident-heading\">Незапланированная ситуация</h2>")
            .append("<p>Выберите, что случилось. Агенты сами найдут замену или новое время, и страница обновится.</p></div>")
            .append("<form class=\"incident-form\" id=\"incident-form\"><label>Что случилось<select id=\"incident-kind\">")
            .append("<option value=\"room-off\">Аудитория недоступна</option>")
            .append("<option value=\"teacher-sick\">Преподаватель заболел</option>")
            .append("<option value=\"group-off\">Группа занята</option>")
            .append("<option value=\"optimize\">Общая оптимизация</option></select></label>")
            .append("<label data-incident-field>Кто<select id=\"incident-who\"></select></label>")
            .append("<label data-incident-field>День<select id=\"incident-day\"><option value=\"*\">Вся неделя</option>");
        for (int d = 0; d < ds.grid.days(); d++)
            html.append("<option value=\"").append(TimeGrid.DAY_CODES[d]).append("\">").append(TimeGrid.DAY_NAMES[d]).append("</option>");
        html.append("</select></label><label data-incident-field>С пары<select id=\"incident-from\"><option value=\"\">весь день</option>");
        for (int p = 1; p <= ds.grid.pairs(); p++) html.append("<option>").append(p).append("</option>");
        html.append("</select></label><label data-incident-field>По пару<select id=\"incident-to\">");
        for (int p = 1; p <= ds.grid.pairs(); p++) html.append("<option>").append(p).append("</option>");
        html.append("</select></label><button class=\"button button-primary\" type=\"submit\">Применить</button>")
            .append("<button class=\"button\" type=\"button\" id=\"deanery-run\">Пересчитать консультации</button></form>")
            .append("<p class=\"incident-status\" id=\"incident-status\" role=\"status\"></p><template id=\"incident-options\">");
        for (Room r : ds.rooms.values()) incidentOption(html, "room-off", r.id, r.name);
        for (Teacher t : ds.teachers.values()) incidentOption(html, "teacher-sick", t.id, t.name);
        for (Group g : ds.groups.values()) incidentOption(html, "group-off", g.id, g.name);
        html.append("</template></section>");
    }

    private static void incidentOption(StringBuilder html, String kind, String id, String name) {
        html.append("<option data-kind=\"").append(kind).append("\" value=\"").append(esc(id)).append("\">")
            .append(esc(name)).append("</option>");
    }

    private static void filters(StringBuilder html, DataSet ds) {
        html.append("<div class=\"filters\" id=\"filters\" hidden><div class=\"owner-tabs\" role=\"group\" aria-label=\"Вид расписания\">");
        if (!ds.groups.isEmpty()) filterButton(html, "group", "Группы", "Группа");
        if (!ds.teachers.isEmpty()) filterButton(html, "teacher", "Преподаватели", "Преподаватель");
        if (!ds.rooms.isEmpty()) filterButton(html, "room", "Аудитории", "Аудитория");
        html.append("</div><div class=\"owner-picker\"><label for=\"owner-select\" id=\"owner-label\">Группа</label>")
            .append("<select id=\"owner-select\"></select></div>");
        if (!ds.students.isEmpty()) {
            html.append("<button class=\"button student-button\" type=\"button\" id=\"open-student\" aria-haspopup=\"dialog\">")
                .append("<span class=\"search-icon\" aria-hidden=\"true\"></span>Найти студента</button>");
        }
        html.append("</div>");
        if (ds.students.isEmpty()) return;
        html.append("<dialog id=\"student-dialog\" aria-labelledby=\"student-title\"><div class=\"dialog-heading\">")
            .append("<h2 id=\"student-title\">Найти студента</h2><form method=\"dialog\"><button type=\"submit\" class=\"dialog-close\"")
            .append(" aria-label=\"Закрыть\">×</button></form></div><p>Введите код студента или название группы.</p>")
            .append("<label for=\"student-code\">Код или группа</label><input id=\"student-code\" type=\"search\" autocomplete=\"off\"")
            .append(" placeholder=\"Например, PRO303-26\" autofocus><p class=\"search-status\" id=\"student-status\" role=\"status\"></p>")
            .append("<div class=\"student-results\" id=\"student-results\" aria-label=\"Результаты поиска\"></div><template id=\"student-data\">");
        for (Student student : ds.students.values()) {
            html.append("<button type=\"button\" data-go=\"").append(esc("group-" + student.groupId)).append("\"><strong>")
                .append(esc(student.id)).append("</strong><span>").append(esc(ds.groupName(student.groupId))).append("</span></button>");
        }
        html.append("</template></dialog>");
    }

    private static void filterButton(StringBuilder html, String kind, String title, String label) {
        html.append("<button type=\"button\" data-kind=\"").append(kind).append("\" data-label=\"").append(label)
            .append("\" aria-pressed=\"false\">").append(title).append("</button>");
    }

    private static void owner(StringBuilder html, DataSet ds, Map<String, Placement> placements, char kind, String id,
                              Map<Integer, Task> week, ScheduleFeed.Consultations consultations) {
        String type = kind == 'g' ? "group" : kind == 't' ? "teacher" : "room";
        String title = kind == 'g' ? ds.groupName(id) : kind == 't' ? ds.teacherName(id) : ds.roomName(id);
        String description = "";
        if (kind == 'g') {
            int size = ds.groups.get(id).size;
            description = size + " " + word(size, "студент", "студента", "студентов");
        } else if (kind == 'r') {
            int size = ds.rooms.get(id).capacity;
            description = size + " " + word(size, "место", "места", "мест");
        }
        Map<Integer, List<Consultation>> consult = new TreeMap<Integer, List<Consultation>>();
        if (consultations != null && kind != 'r') {
            for (Consultation c : consultations.items)
                if (c.slot >= 0 && id.equals(kind == 'g' ? c.groupId : c.teacherId))
                    consult.computeIfAbsent(c.slot, k -> new ArrayList<Consultation>()).add(c);
        }
        int consultCount = 0;
        for (List<Consultation> list : consult.values()) consultCount += list.size();
        html.append("<section class=\"owner\" id=\"").append(esc(type + "-" + id))
            .append("\" data-owner=\"").append(type).append("\"><div class=\"owner-heading\"><div><h2 tabindex=\"-1\">")
            .append(esc(title)).append("</h2><p>").append(lessons(week.size())).append(" за неделю");
        if (consultCount > 0) html.append(" <span aria-hidden=\"true\">·</span> ").append(consultCount).append(' ')
            .append(word(consultCount, "консультация", "консультации", "консультаций"));
        if (!description.isEmpty()) html.append(" <span aria-hidden=\"true\">·</span> ").append(description);
        html.append("</p></div><ul class=\"legend\" aria-label=\"Виды занятий\">");
        for (LessonType lessonType : LessonType.values())
            html.append("<li class=\"").append(lessonType.name()).append("\">").append(lessonLabel(lessonType)).append("</li>");
        if (consultations != null && kind != 'r') html.append("<li class=\"CONSULTATION\">Консультация</li>");
        html.append("</ul></div>");
        int[] dailyCount = new int[ds.grid.days()];
        for (int slot : week.keySet()) dailyCount[ds.grid.dayOf(slot)]++;
        dayControls(html, dailyCount);
        weekGrid(html, ds, placements, title, week, consult, kind);
        for (int day = 0; day < ds.grid.days(); day++) dayList(html, ds, placements, week, consult, kind, day, dailyCount[day]);
        html.append("</section>");
    }

    private static void dayControls(StringBuilder html, int[] dailyCount) {
        html.append("<div class=\"day-controls\" role=\"group\" aria-label=\"День недели\" hidden>")
            .append("<button type=\"button\" data-day=\"week\" aria-pressed=\"true\">Неделя</button>");
        for (int d = 0; d < dailyCount.length; d++) {
            html.append("<button type=\"button\" data-day=\"").append(d).append("\" aria-pressed=\"false\" aria-label=\"")
                .append(TimeGrid.DAY_NAMES[d]).append(", ").append(lessons(dailyCount[d])).append("\">")
                .append("<span>").append(TimeGrid.DAY_CODES[d]).append("</span><small aria-hidden=\"true\">")
                .append(dailyCount[d]).append("</small></button>");
        }
        html.append("</div>");
    }

    private static void weekGrid(StringBuilder html, DataSet ds, Map<String, Placement> placements, String title,
                                 Map<Integer, Task> week, Map<Integer, List<Consultation>> consult, char kind) {
        TimeGrid grid = ds.grid;
        html.append("<div class=\"week-view\" data-view=\"week\">")
            .append("<p class=\"week-hint\">Прокрутите таблицу в сторону, чтобы увидеть все дни.</p>")
            .append("<div class=\"week-scroll\" tabindex=\"0\"")
            .append(" role=\"region\" aria-label=\"Таблица на неделю. При необходимости прокрутите по горизонтали.\">")
            .append("<table class=\"week-grid\" style=\"--days:").append(grid.days()).append("\"><caption class=\"visually-hidden\">")
            .append(esc("Расписание на неделю · " + title)).append("</caption><colgroup><col class=\"pair-column\"><col span=\"")
            .append(grid.days()).append("\"></colgroup><thead><tr><th scope=\"col\">Пара / время</th>");
        for (int day = 0; day < grid.days(); day++) html.append("<th scope=\"col\">").append(TimeGrid.DAY_NAMES[day]).append("</th>");
        html.append("</tr></thead><tbody>");
        for (int pair = 1; pair <= grid.pairs(); pair++) {
            html.append("<tr><th scope=\"row\"><strong>").append(pair).append(" пара</strong><span>")
                .append(esc(pairTime(grid, pair))).append("</span></th>");
            for (int day = 0; day < grid.days(); day++) {
                Task task = week.get(grid.slot(day, pair));
                List<Consultation> extra = consult.get(grid.slot(day, pair));
                html.append("<td>");
                if (task == null && extra == null) html.append("<span class=\"empty-slot\" aria-hidden=\"true\">—</span><span class=\"visually-hidden\">Свободно</span>");
                if (task != null) lesson(html, ds, task, placements.get(task.id), kind);
                if (extra != null) for (Consultation c : extra) consultation(html, ds, c, kind);
                html.append("</td>");
            }
            html.append("</tr>");
        }
        html.append("</tbody></table></div></div>");
    }

    private static void dayList(StringBuilder html, DataSet ds, Map<String, Placement> placements, Map<Integer, Task> week,
                                Map<Integer, List<Consultation>> consult, char kind, int day, int count) {
        html.append("<section class=\"day-view\" data-view=\"").append(day).append("\" hidden><h3>")
            .append(TimeGrid.DAY_NAMES[day]).append(" <span>").append(lessons(count)).append("</span></h3>");
        boolean any = count > 0;
        for (int slot : consult.keySet()) any |= ds.grid.dayOf(slot) == day;
        if (!any) html.append("<p class=\"day-empty\">В этот день занятий нет.</p>");
        else {
            html.append("<ol class=\"day-list\">");
            for (int pair = 1; pair <= ds.grid.pairs(); pair++) {
                Task task = week.get(ds.grid.slot(day, pair));
                if (task != null) {
                    dayTime(html, ds.grid, pair);
                    lesson(html, ds, task, placements.get(task.id), kind);
                    html.append("</li>");
                }
                List<Consultation> extra = consult.get(ds.grid.slot(day, pair));
                if (extra != null) for (Consultation c : extra) {
                    dayTime(html, ds.grid, pair);
                    consultation(html, ds, c, kind);
                    html.append("</li>");
                }
            }
            html.append("</ol>");
        }
        html.append("</section>");
    }

    private static void dayTime(StringBuilder html, TimeGrid grid, int pair) {
        html.append("<li><div class=\"day-time\"><strong>").append(pair).append(" пара</strong><span>")
            .append(esc(pairTime(grid, pair))).append("</span></div>");
    }

    /** Карточка консультации деканата в расписании группы или преподавателя. */
    private static void consultation(StringBuilder html, DataSet ds, Consultation c, char kind) {
        html.append("<div class=\"lesson CONSULTATION\"><div class=\"lesson-tags\"><span>Консультация</span></div>")
            .append("<strong class=\"lesson-title\">").append(esc(c.title)).append("</strong><span class=\"lesson-place\">")
            .append(esc("Кабинет " + c.room + " (деканат)")).append("</span>");
        if (kind == 'g') lessonLink(html, "teacher-" + c.teacherId, ds.teacherName(c.teacherId), "Преподаватель");
        else lessonLink(html, "group-" + c.groupId, ds.groupName(c.groupId), "Группа");
        html.append("</div>");
    }

    /** Раздел страницы со всеми консультациями деканата, как в consultations.txt. */
    private static void consultations(StringBuilder html, DataSet ds, ScheduleFeed.Consultations shown,
                                      ScheduleFeed.Consultations before) {
        html.append("<section class=\"consultations\" id=\"consultations\" aria-labelledby=\"consultations-heading\">")
            .append("<div class=\"quality-heading\"><h2 id=\"consultations-heading\">Консультации деканата</h2><p>")
            .append("Время подобрала МАС деканата по версии расписания ").append(shown.revision)
            .append(" <span aria-hidden=\"true\">·</span> кабинет ").append(esc(shown.room))
            .append(" <span aria-hidden=\"true\">·</span> назначено ").append(shown.assigned()).append(" из ")
            .append(shown.items.size()).append("</p></div><div class=\"table-scroll\" tabindex=\"0\" role=\"region\"")
            .append(" aria-label=\"Консультации деканата. При необходимости прокрутите по горизонтали.\">")
            .append("<table class=\"consultation-table\"><thead><tr><th scope=\"col\">Время</th><th scope=\"col\">Консультация</th>")
            .append("<th scope=\"col\">Группа</th><th scope=\"col\">Преподаватель</th>");
        if (before != null) html.append("<th scope=\"col\">До сбоев</th>");
        html.append("</tr></thead><tbody>");
        for (Consultation c : shown.items) {
            html.append("<tr><td>");
            if (c.slot >= 0) html.append("<strong>").append(slotTitle(ds.grid, c.slot)).append("</strong><span>")
                .append(esc(pairTime(ds.grid, ds.grid.pairOf(c.slot)))).append("</span>");
            else html.append("<strong class=\"check-alert\">Не назначена</strong><span>").append(esc(c.reason)).append("</span>");
            html.append("</td><th scope=\"row\">").append(esc(c.title)).append("</th><td>");
            ownerLink(html, "group-" + c.groupId, ds.groupName(c.groupId));
            html.append("</td><td>");
            ownerLink(html, "teacher-" + c.teacherId, ds.teacherName(c.teacherId));
            html.append("</td>");
            if (before != null) {
                Consultation old = before.get(c.id);
                html.append("<td>").append(old == null ? "—" : old.slot < 0 ? "Не назначена"
                    : old.slot == c.slot ? "<span class=\"unchanged\">Без изменений</span>" : slotTitle(ds.grid, old.slot)).append("</td>");
            }
            html.append("</tr>");
        }
        html.append("</tbody></table></div></section>");
    }

    private static void ownerLink(StringBuilder html, String id, String name) {
        html.append("<a href=\"#").append(esc(id)).append("\" data-go=\"").append(esc(id)).append("\">").append(esc(name)).append("</a>");
    }

    private static String slotTitle(TimeGrid grid, int slot) {
        return TimeGrid.DAY_NAMES[grid.dayOf(slot)] + ", " + grid.pairOf(slot) + " пара";
    }

    private static void lesson(StringBuilder html, DataSet ds, Task task, Placement placement, char kind) {
        html.append("<div class=\"lesson ").append(task.type.name()).append("\"><div class=\"lesson-tags\"><span>")
            .append(lessonLabel(task.type)).append("</span>");
        if (task.isStream()) html.append("<span>Поток</span>");
        if (!placement.teacherId.equals(task.teacherId)) html.append("<span class=\"substitution\">Замена</span>");
        html.append("</div><strong class=\"lesson-title\">").append(esc(task.discipline)).append("</strong>");
        if (kind != 'r') lessonLink(html, "room-" + placement.roomId, ds.roomName(placement.roomId), "Аудитория");
        if (kind != 't') lessonLink(html, "teacher-" + placement.teacherId, ds.teacherName(placement.teacherId), "Преподаватель");
        if (kind != 'g') html.append("<span class=\"lesson-groups\">").append(esc(groupsOf(ds, task))).append("</span>");
        else if (task.isStream()) {
            html.append("<details class=\"stream-groups\"><summary>").append(task.groupIds.size()).append(' ')
                .append(word(task.groupIds.size(), "группа", "группы", "групп"))
                .append("</summary><p>").append(esc(groupsOf(ds, task))).append("</p></details>");
        }
        html.append("</div>");
    }

    private static void lessonLink(StringBuilder html, String id, String name, String label) {
        html.append("<a class=\"lesson-link\" href=\"#").append(esc(id)).append("\" data-go=\"").append(esc(id))
            .append("\" aria-label=\"").append(label).append(" ").append(esc(name)).append("\">").append(esc(name)).append("</a>");
    }

    private static void quality(StringBuilder html, DataSet ds, Objective objective, List<String> problems,
                                Map<String, String> unplaced, List<String> incidents) {
        double lower = Objective.lowerBound(ds);
        html.append("<section class=\"quality\" id=\"quality\" aria-labelledby=\"quality-heading\">")
            .append("<div class=\"quality-heading\"><h2 id=\"quality-heading\">Качество расписания</h2>")
            .append("<p>Чем меньше суммарный штраф F, тем удобнее расписание по заданным критериям.</p></div>")
            .append("<dl class=\"quality-metrics\"><div><dt>Суммарный штраф F</dt><dd>").append(number(objective.total))
            .append("</dd></div><div><dt>Нижняя граница</dt><dd>").append(number(lower))
            .append("</dd></div><div><dt>Разница с границей</dt><dd>").append(number(Math.max(0, objective.total - lower)))
            .append("</dd></div><div><dt>Жёсткие ограничения</dt><dd class=\"")
            .append(problems.isEmpty() ? "check-ok\">Без нарушений" : "check-alert\">" + problems.size() + " " + word(problems.size(), "нарушение", "нарушения", "нарушений"))
            .append("</dd></div></dl>");
        if (!problems.isEmpty()) {
            html.append("<ul class=\"problem-list\">");
            for (String problem : problems) html.append("<li>").append(esc(problem)).append("</li>");
            html.append("</ul>");
        }
        if (!unplaced.isEmpty()) {
            html.append("<section id=\"unplaced\"><h3>Занятия без назначения</h3><ul class=\"problem-list\">");
            for (Map.Entry<String, String> entry : unplaced.entrySet())
                html.append("<li><strong>").append(esc(ds.describe(entry.getKey()))).append("</strong> · ").append(esc(entry.getValue())).append("</li>");
            html.append("</ul></section>");
        }
        html.append("<details class=\"disclosure\"><summary>Из чего складывается штраф</summary>")
            .append("<table class=\"penalties\"><thead><tr><th scope=\"col\">Критерий</th><th scope=\"col\">Значение</th>")
            .append("<th scope=\"col\">Вес</th><th scope=\"col\">Штраф</th></tr></thead><tbody>");
        for (Objective.Penalty penalty : objective.penalties(ds.config)) {
            html.append("<tr><th scope=\"row\">").append(esc(penalty.name)).append("</th><td>").append(number(penalty.amount))
                .append("</td><td>").append(number(penalty.weight)).append("</td><td>").append(number(penalty.amount * penalty.weight))
                .append("</td></tr>");
        }
        html.append("</tbody></table></details></section>");
        if (!incidents.isEmpty()) changes(html, incidents);
    }

    /**
     * Журнал изменений: строка без отступа — событие (сбой или оптимизация), строки с отступом — переносы занятий
     * после этого события, строка «Итог» — оценка расписания после обработки события.
     */
    private static void changes(StringBuilder html, List<String> incidents) {
        html.append("<details class=\"disclosure changes\" id=\"changes\"><summary>Журнал изменений</summary><ol class=\"change-list\">");
        boolean item = false, nested = false;
        for (String incident : incidents) {
            String text = incident.trim();
            if (text.isEmpty()) continue;
            if (!item || !Character.isWhitespace(incident.charAt(0))) {
                if (nested) html.append("</ul>");
                if (item) html.append("</li>");
                html.append("<li><strong>").append(esc(text)).append("</strong>");
                item = true;
                nested = false;
            } else if (text.startsWith("Итог")) {
                if (nested) html.append("</ul>");
                nested = false;
                html.append("<p class=\"change-result\">").append(esc(text)).append("</p>");
            } else {
                if (!nested) html.append("<ul>");
                nested = true;
                int colon = text.indexOf(": ");
                html.append("<li>");
                if (colon > 0) html.append("<span class=\"change-what\">").append(esc(text.substring(0, colon + 1)))
                    .append("</span>").append(esc(text.substring(colon + 1)));
                else html.append(esc(text));
                html.append("</li>");
            }
        }
        if (nested) html.append("</ul>");
        if (item) html.append("</li>");
        html.append("</ol></details>");
    }

    private static String lessons(int count) {
        return count + " " + word(count, "занятие", "занятия", "занятий");
    }

    private static String word(int count, String one, String few, String many) {
        if (count % 100 >= 11 && count % 100 <= 14) return many;
        if (count % 10 == 1) return one;
        return count % 10 >= 2 && count % 10 <= 4 ? few : many;
    }

    private static String lessonLabel(LessonType type) {
        if (type == LessonType.LECTURE) return "Лекция";
        if (type == LessonType.PRACTICE) return "Практика";
        return "Лабораторная";
    }

    private static String pairTime(TimeGrid grid, int pair) {
        return grid.pairTime(pair).replaceAll("(?<=\\d)\\s*-\\s*(?=\\d)", "–");
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.2f", value).replace('.', ',');
    }

    private static String asset(String name) throws IOException {
        try (InputStream input = HtmlScheduleWriter.class.getResourceAsStream("web/" + name)) {
            if (input == null) throw new IOException("Не найден ресурс HTML: " + name + ". Выполните сборку проекта.");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int read; (read = input.read(buffer)) != -1;) bytes.write(buffer, 0, read);
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String esc(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
