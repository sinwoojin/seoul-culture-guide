package culture.web;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class Schedule {
    private static final String DAYS = "월화수목금토일";
    private static final String TIME = "(?:[01][0-9]|2[0-3]):[0-5][0-9]";
    private static final Pattern DATED = Pattern.compile("([0-9]{4}[-.][0-9]{2}[-.][0-9]{2})(.*)");
    private static final Pattern WEEKLY = Pattern.compile("([월화수목금토일])요일(?:\\s*~\\s*([월화수목금토일])요일)?(.*)");
    private static final Pattern MEAL = Pattern.compile(
        "매주 ([월화수목금토일])요일 (" + TIME + ")\\s*~\\s*(" + TIME
        + ")\\s*\\((" + TIME + ") 식사 / (" + TIME + ") 공연\\)");
    private static final Pattern TIMES = Pattern.compile(TIME + "(?:\\s*,\\s*" + TIME + ")*");
    private static final Pattern NEXT_TIME = Pattern.compile("\\s*" + TIME + "(?=\\s*(?:,|;|\\n|$))");

    record Day(LocalDate date, String status, List<String> times) {}
    private record Rule(boolean closed, List<String> times) {}

    static List<Day> eventDays(String input, LocalDate eventStart, LocalDate eventEnd, LocalDate from, LocalDate to) {
        // A bare time is unambiguous only when the event itself is a single date.
        if (eventStart.equals(eventEnd) && TIMES.matcher(input.strip()).matches()) {
            return days(eventStart + " " + input.strip(), from, to);
        }
        return days(input, from, to);
    }

    static List<Day> days(String input, LocalDate from, LocalDate to) {
        String value = input.strip();
        var meal = MEAL.matcher(value);
        var weekdays = new HashMap<DayOfWeek, Rule>();
        var dates = new HashMap<LocalDate, Rule>();
        boolean complete = value.startsWith("전체 일정:") || value.startsWith("전 회차:");
        boolean uncertain = false;
        if (meal.matches() && validMeal(meal.group(2), meal.group(3), meal.group(4), meal.group(5))) {
            weekdays.put(dayOfWeek(meal.group(1)), new Rule(false, List.of(meal.group(5))));
        } else {
            if (complete) value = value.substring(value.indexOf(':') + 1).strip();
            for (String clause : clauses(value)) {
                var dated = DATED.matcher(clause);
                var weekly = WEEKLY.matcher(clause.replaceFirst("^매주\\s+", ""));
                try {
                    if (dated.matches()) {
                        put(dates, LocalDate.parse(dated.group(1).replace('.', '-')), rule(dated.group(2)));
                    } else if (weekly.matches()) {
                        var first = dayOfWeek(weekly.group(1));
                        var last = weekly.group(2) == null ? first : dayOfWeek(weekly.group(2));
                        if (first.getValue() > last.getValue()) throw new IllegalArgumentException();
                        for (int day = first.getValue(); day <= last.getValue(); day++) {
                            put(weekdays, DayOfWeek.of(day), rule(weekly.group(3)));
                        }
                    } else {
                        uncertain = true;
                    }
                } catch (RuntimeException invalidRule) {
                    uncertain = true;
                }
            }
        }
        complete = complete && !uncertain && weekdays.isEmpty() && !dates.isEmpty();
        boolean recurring = weekdays.values().stream().anyMatch(rule -> !rule.closed());
        var result = new ArrayList<Day>();
        for (var date = from; !date.isAfter(to); date = date.plusDays(1)) {
            Rule rule = dates.get(date);
            if (rule == null && complete) continue;
            if (rule == null && !uncertain) {
                rule = weekdays.get(date.getDayOfWeek());
                if (rule == null && recurring && dates.isEmpty()) continue;
            }
            if (rule == null) result.add(new Day(date, "checkOfficial", List.of()));
            else if (!rule.closed()) result.add(new Day(date, "confirmed", rule.times()));
        }
        return result;
    }

    private static boolean validMeal(String start, String end, String meal, String performance) {
        return start.compareTo(meal) <= 0 && meal.compareTo(performance) <= 0
            && performance.compareTo(end) < 0;
    }

    private static DayOfWeek dayOfWeek(String day) {
        return DayOfWeek.of(DAYS.indexOf(day) + 1);
    }

    private static <T> void put(Map<T, Rule> rules, T key, Rule incoming) {
        rules.merge(key, incoming, (old, next) -> {
            if (old.closed() || next.closed()) return new Rule(true, List.of());
            return new Rule(false, java.util.stream.Stream.concat(old.times().stream(), next.times().stream())
                .distinct().sorted(Comparator.naturalOrder()).toList());
        });
    }

    private static Rule rule(String suffix) {
        String value = suffix.strip();
        if (value.equals("휴관") || value.equals("공연 없음")) return new Rule(true, List.of());
        if (value.isEmpty()) return new Rule(false, List.of());
        if (value.startsWith("(") && value.endsWith(")")) value = value.substring(1, value.length() - 1);
        if (!TIMES.matcher(value).matches()) throw new IllegalArgumentException();
        return new Rule(false, Pattern.compile("\\s*,\\s*").splitAsStream(value)
            .map(LocalTime::parse).map(LocalTime::toString).distinct().sorted().toList());
    }

    private static List<String> clauses(String value) {
        var clauses = new ArrayList<String>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '(') depth++;
            if (character == ')') depth--;
            if (character == ',' && depth == 0 && NEXT_TIME.matcher(value.substring(i + 1)).lookingAt()) continue;
            if (depth == 0 && (character == ',' || character == ';' || character == '\n')) {
                clauses.add(value.substring(start, i).strip());
                start = i + 1;
            }
        }
        clauses.add(value.substring(start).strip());
        return clauses;
    }
}
