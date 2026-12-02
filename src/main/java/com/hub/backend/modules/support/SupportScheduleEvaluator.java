package com.hub.backend.modules.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 客服班次判定：同时支持人工周历格式与现有 AI {@code days/start/end} 简易格式。
 *
 * <pre>
 * // 人工 / 推荐
 * {
 *   "weeks": {
 *     "mon": [["09:00","12:00"],["13:30","18:00"]],
 *     "sat": []
 *   },
 *   "holidays": ["2026-01-01"],
 *   "holiday_overrides": { "2026-01-01": [["10:00","14:00"]] }
 * }
 *
 * // AI 兼容
 * { "days": ["MON","TUE"], "start": "09:00", "end": "18:00" }
 * </pre>
 */
@Component
public final class SupportScheduleEvaluator {

    private static final Map<String, DayOfWeek> DAY_KEYS = Map.ofEntries(
            Map.entry("mon", DayOfWeek.MONDAY),
            Map.entry("monday", DayOfWeek.MONDAY),
            Map.entry("tue", DayOfWeek.TUESDAY),
            Map.entry("tues", DayOfWeek.TUESDAY),
            Map.entry("tuesday", DayOfWeek.TUESDAY),
            Map.entry("wed", DayOfWeek.WEDNESDAY),
            Map.entry("wednesday", DayOfWeek.WEDNESDAY),
            Map.entry("thu", DayOfWeek.THURSDAY),
            Map.entry("thur", DayOfWeek.THURSDAY),
            Map.entry("thurs", DayOfWeek.THURSDAY),
            Map.entry("thursday", DayOfWeek.THURSDAY),
            Map.entry("fri", DayOfWeek.FRIDAY),
            Map.entry("friday", DayOfWeek.FRIDAY),
            Map.entry("sat", DayOfWeek.SATURDAY),
            Map.entry("saturday", DayOfWeek.SATURDAY),
            Map.entry("sun", DayOfWeek.SUNDAY),
            Map.entry("sunday", DayOfWeek.SUNDAY)
    );

    private final ObjectMapper objectMapper;

    public SupportScheduleEvaluator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public boolean withinBusinessHours(String scheduleJson, String timezone, ZonedDateTime at) {
        ZonedDateTime instant = at.withZoneSameInstant(resolveZone(timezone));
        Map<String, Object> schedule = parse(scheduleJson);
        if (schedule == null) {
            return true;
        }
        if (schedule.containsKey("weeks")) {
            return withinWeeksFormat(schedule, instant);
        }
        return withinLegacyFormat(schedule, instant);
    }

    public boolean withinBusinessHours(String scheduleJson, String timezone) {
        return withinBusinessHours(scheduleJson, timezone, ZonedDateTime.now(resolveZone(timezone)));
    }

    /**
     * 下一次进入营业时段的时刻；若当前已在营业中返回 empty；无法解析时 empty。
     */
    public Optional<ZonedDateTime> nextOpenAt(String scheduleJson, String timezone, ZonedDateTime from) {
        ZoneId zone = resolveZone(timezone);
        ZonedDateTime instant = from.withZoneSameInstant(zone);
        Map<String, Object> schedule = parse(scheduleJson);
        if (schedule == null) {
            return Optional.empty();
        }
        if (withinBusinessHours(scheduleJson, timezone, instant)) {
            return Optional.empty();
        }
        // 向前扫描最多 14 天，覆盖跨周休息。
        for (int dayOffset = 0; dayOffset <= 14; dayOffset++) {
            LocalDate date = instant.toLocalDate().plusDays(dayOffset);
            List<LocalTime[]> windows = resolveWindowsForDate(schedule, date);
            for (LocalTime[] window : windows) {
                ZonedDateTime start = ZonedDateTime.of(date, window[0], zone);
                if (dayOffset == 0 && !start.isAfter(instant)) {
                    continue;
                }
                return Optional.of(start);
            }
        }
        return Optional.empty();
    }

    private boolean withinWeeksFormat(Map<String, Object> schedule, ZonedDateTime instant) {
        List<LocalTime[]> windows = resolveWindowsForDate(schedule, instant.toLocalDate());
        LocalTime current = instant.toLocalTime();
        for (LocalTime[] window : windows) {
            if (inWindow(current, window[0], window[1])) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private List<LocalTime[]> resolveWindowsForDate(Map<String, Object> schedule, LocalDate date) {
        String dateKey = date.toString();
        Object overridesRaw = schedule.get("holiday_overrides");
        if (overridesRaw instanceof Map<?, ?> overrides && overrides.containsKey(dateKey)) {
            return parseWindows(overrides.get(dateKey));
        }
        Object holidaysRaw = schedule.get("holidays");
        if (holidaysRaw instanceof List<?> holidays) {
            for (Object holiday : holidays) {
                if (holiday != null && dateKey.equals(String.valueOf(holiday).strip())) {
                    return List.of();
                }
            }
        }
        if (schedule.containsKey("weeks")) {
            Object weeksRaw = schedule.get("weeks");
            if (!(weeksRaw instanceof Map<?, ?> weeks)) {
                return List.of();
            }
            String key = dayKey(date.getDayOfWeek());
            Object dayWindows = weeks.get(key);
            if (dayWindows == null) {
                // 兼容 MONDAY / Monday
                dayWindows = weeks.get(date.getDayOfWeek().name().toLowerCase(Locale.ROOT));
            }
            return parseWindows(dayWindows);
        }
        // legacy：按 days + start/end 合成单窗口
        List<String> days = (List<String>) schedule.getOrDefault("days", List.of());
        if (!days.isEmpty() && days.stream().noneMatch(day -> matchesDay(day, date.getDayOfWeek()))) {
            return List.of();
        }
        String start = String.valueOf(schedule.getOrDefault("start", "09:00"));
        String end = String.valueOf(schedule.getOrDefault("end", "18:00"));
        List<LocalTime[]> single = new ArrayList<>(1);
        single.add(new LocalTime[]{parseTime(start), parseTime(end)});
        return single;
    }

    private boolean withinLegacyFormat(Map<String, Object> schedule, ZonedDateTime instant) {
        List<LocalTime[]> windows = resolveWindowsForDate(schedule, instant.toLocalDate());
        LocalTime current = instant.toLocalTime();
        for (LocalTime[] window : windows) {
            if (inWindow(current, window[0], window[1])) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private List<LocalTime[]> parseWindows(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<LocalTime[]> windows = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof List<?> pair) || pair.size() < 2) {
                continue;
            }
            windows.add(new LocalTime[]{
                    parseTime(String.valueOf(pair.get(0))),
                    parseTime(String.valueOf(pair.get(1)))
            });
        }
        return windows;
    }

    private Map<String, Object> parse(String scheduleJson) {
        if (scheduleJson == null || scheduleJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> map = objectMapper.readValue(scheduleJson, new TypeReference<>() {
            });
            // 规范化 weeks 的 key 为小写三字母
            Object weeksRaw = map.get("weeks");
            if (weeksRaw instanceof Map<?, ?> weeks) {
                Map<String, Object> normalized = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : weeks.entrySet()) {
                    if (entry.getKey() == null) {
                        continue;
                    }
                    String key = String.valueOf(entry.getKey()).strip().toLowerCase(Locale.ROOT);
                    DayOfWeek day = DAY_KEYS.get(key);
                    if (day != null) {
                        normalized.put(dayKey(day), entry.getValue());
                    } else {
                        normalized.put(key, entry.getValue());
                    }
                }
                map.put("weeks", normalized);
            }
            return map;
        } catch (Exception exception) {
            return null;
        }
    }

    private static boolean inWindow(LocalTime current, LocalTime start, LocalTime end) {
        if (end.isAfter(start)) {
            return !current.isBefore(start) && current.isBefore(end);
        }
        // 跨午夜：如 22:00-02:00
        return !current.isBefore(start) || current.isBefore(end);
    }

    private static LocalTime parseTime(String raw) {
        String value = raw == null ? "00:00" : raw.strip();
        if (value.length() > 5) {
            value = value.substring(0, 5);
        }
        return LocalTime.parse(value);
    }

    private static ZoneId resolveZone(String timezone) {
        try {
            return ZoneId.of(timezone == null || timezone.isBlank() ? "Asia/Shanghai" : timezone.strip());
        } catch (Exception exception) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private static String dayKey(DayOfWeek day) {
        return switch (day) {
            case MONDAY -> "mon";
            case TUESDAY -> "tue";
            case WEDNESDAY -> "wed";
            case THURSDAY -> "thu";
            case FRIDAY -> "fri";
            case SATURDAY -> "sat";
            case SUNDAY -> "sun";
        };
    }

    private static boolean matchesDay(String raw, DayOfWeek day) {
        if (raw == null) {
            return false;
        }
        String value = raw.strip().toLowerCase(Locale.ROOT);
        DayOfWeek mapped = DAY_KEYS.get(value);
        if (mapped != null) {
            return mapped == day;
        }
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        return upper.equals(day.name())
                || upper.equals(day.name().substring(0, 3))
                || upper.startsWith(String.valueOf(day.getValue()));
    }
}
