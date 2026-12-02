package uz.b2c.kapitalbank.commons.observability;

import java.net.URI;

/**
 * Адрес внешней системы для записи об исходящем вызове: хост без учётных данных и порт. Используется и
 * интерцептором RestTemplate, и реактивным фильтром WebClient, поэтому не зависит от транспорта.
 */
public final class UriTarget {

    private static final int HTTP_PORT = 80;
    private static final int HTTPS_PORT = 443;

    private UriTarget() {
    }

    /** Хост без учётных данных: из URI, а если URI его не разобрал (подчёркивание в имени) — из authority. */
    public static String host(final URI uri) {
        if (uri.getHost() != null) {
            return uri.getHost();
        }
        String authority = uri.getRawAuthority();
        if (authority == null) {
            return null;
        }
        int at = authority.lastIndexOf('@');
        String hostPort = at < 0 ? authority : authority.substring(at + 1);
        if (hostPort.startsWith("[")) {
            int end = hostPort.indexOf(']');
            return end > 0 ? hostPort.substring(0, end + 1) : hostPort;
        }
        int colon = hostPort.lastIndexOf(':');
        return colon < 0 ? hostPort : hostPort.substring(0, colon);
    }

    /** Порт из URL или -1, в том числе когда URI не разобрал authority. */
    public static int explicitPort(final URI uri) {
        if (uri.getHost() != null || uri.getRawAuthority() == null) {
            return uri.getPort();
        }
        String authority = uri.getRawAuthority();
        String hostPort = authority.substring(authority.lastIndexOf('@') + 1);
        int colon = hostPort.lastIndexOf(':');
        if (colon < 0 || hostPort.lastIndexOf(']') > colon) {
            return -1;
        }
        try {
            return Integer.parseInt(hostPort.substring(colon + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Порт по умолчанию для схемы, как требует OpenTelemetry для server.port. */
    public static Integer defaultPort(final URI uri) {
        String scheme = uri.getScheme();
        return "https".equalsIgnoreCase(scheme) ? Integer.valueOf(HTTPS_PORT)
            : "http".equalsIgnoreCase(scheme) ? Integer.valueOf(HTTP_PORT) : null;
    }

    /** {@code server.address} по OpenTelemetry: хост без скобок у IPv6, через маскер текста лога. */
    public static String serverAddress(final String host) {
        return host == null ? null
            : uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker.maskOrPlaceholder(ForwardedHeaders.stripPort(host));
    }
}
