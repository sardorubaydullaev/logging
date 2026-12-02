package uz.b2c.kapitalbank.commons.observability;

import java.util.List;
import java.util.Locale;

/**
 * Список хостов, которым передаётся пользовательский контекст ({@code UserGuid}, {@code DeviceId}).
 * Шаблон — имя хоста целиком, либо с {@code *} в начале или в конце. Пустой список — передавать всем,
 * как делала прежняя библиотека.
 */
public final class HostMatcher {

    private HostMatcher() {
    }

    /** Приводит шаблоны к нижнему регистру один раз, при создании настроек. */
    public static List<String> normalize(final List<String> patterns) {
        return patterns.stream().map(pattern -> pattern.toLowerCase(Locale.ROOT).trim()).toList();
    }

    public static boolean allowed(final List<String> patterns, final String host) {
        if (patterns.isEmpty()) {
            return true;
        }
        String lower = host == null ? "" : host.toLowerCase(Locale.ROOT);
        return patterns.stream().anyMatch(pattern -> matches(pattern, lower));
    }

    private static boolean matches(final String pattern, final String host) {
        if (pattern.startsWith("*")) {
            return host.endsWith(pattern.substring(1));
        }
        if (pattern.endsWith("*")) {
            return host.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return host.equals(pattern);
    }
}
