package uz.b2c.kapitalbank.commons.observability;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Адрес запроса глазами клиента для сервлета, как требует OpenTelemetry для HTTP server. Разбор заголовков —
 * в {@link ForwardedHeaders}: ту же логику использует реактивный фильтр, у которого нет {@code HttpServletRequest}.
 */
public final class Forwarded {

    private Forwarded() {
    }

    public static String scheme(final HttpServletRequest request) {
        return ForwardedHeaders.scheme(request::getHeader, request.getScheme());
    }

    /** {@code server.address}: хост без порта, IPv6 без скобок, замаскированный. */
    public static String host(final HttpServletRequest request) {
        return ForwardedHeaders.host(request::getHeader, request.getServerName());
    }

    /** {@code server.port}: X-Forwarded-Port, порт из authority, иначе порт по схеме или порт соединения. */
    public static Integer port(final HttpServletRequest request) {
        int local = request.getServerPort();
        return ForwardedHeaders.port(request::getHeader, local > 0 ? local : null, request.getScheme());
    }

    /** {@code client.address}: IP или имя клиента без порта, замаскированное. */
    public static String client(final HttpServletRequest request) {
        return ForwardedHeaders.client(request::getHeader, request.getRemoteAddr());
    }

    /** Хост без порта: {@code [2001:db8::1]:4711} → {@code 2001:db8::1}, {@code host:8080} → {@code host}. */
    public static String stripPort(final String host) {
        return ForwardedHeaders.stripPort(host);
    }
}
