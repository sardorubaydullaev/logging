package uz.b2c.kapitalbank.commons.observability.reactive;

import org.apache.logging.log4j.ThreadContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import reactor.util.context.Context;
import reactor.util.context.ContextView;
import uz.b2c.kapitalbank.commons.observability.Correlation;
import uz.b2c.kapitalbank.commons.observability.CorrelationHeaders;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Идентификаторы корреляции в реактивном обмене. В отличие от сервлета, MDC потока здесь не работает: обработка
 * одного запроса идёт на разных потоках, поэтому идентификаторы живут в трёх местах сразу.
 * <ul>
 *   <li>атрибуты {@link ServerWebExchange} — их читает код сервиса, как у прежней реактивной библиотеки
 *       ({@code exchange.getAttribute("correlationId")});</li>
 *   <li>Reactor Context под ключом {@link #CONTEXT_KEY} — оттуда их берут исходящие вызовы WebClient
 *       и {@link CorrelationThreadLocalAccessor}, который возвращает их в MDC;</li>
 *   <li>MDC — на время записи в лог ({@link #withIds}).</li>
 * </ul>
 */
public final class ReactiveCorrelation {

    /** Ключ Reactor Context и {@link CorrelationThreadLocalAccessor}. */
    public static final String CONTEXT_KEY = "uz.kapitalbank.correlation";

    /** Ключи MDC, которые переносятся между потоками. */
    static final List<String> KEYS = List.of(
        Correlation.CORRELATION_ID, Correlation.CLIENT_DEVICE_ID, Correlation.USER_GUID, Correlation.DEVICE_ID);

    private ReactiveCorrelation() {
    }

    /**
     * Идентификаторы входящего запроса: correlationId берётся из заголовков {@code names} и генерируется, если
     * ни один не прислан, а clientDeviceId по умолчанию равен ему — так же, как в сервлетном
     * {@code CorrelationFilter} и в прежней реактивной библиотеке.
     */
    public static Map<String, String> of(final ServerHttpRequest request, final CorrelationHeaders names) {
        HttpHeaders headers = request.getHeaders();
        String correlationId = names.correlationId(headers::getFirst);
        Map<String, String> ids = new LinkedHashMap<>(4);
        ids.put(Correlation.CORRELATION_ID, correlationId);
        ids.put(Correlation.CLIENT_DEVICE_ID, names.clientDeviceId(headers::getFirst, correlationId));
        putIfPresent(ids, Correlation.USER_GUID, headers.getFirst(Correlation.USER_GUID_HEADER));
        putIfPresent(ids, Correlation.DEVICE_ID, headers.getFirst(Correlation.DEVICE_ID_HEADER));
        return Collections.unmodifiableMap(ids);
    }

    /** Кладёт идентификаторы в атрибуты обмена: их читает код сервиса и фильтры gateway. */
    public static void toAttributes(final ServerWebExchange exchange, final Map<String, String> ids) {
        exchange.getAttributes().putAll(ids);
    }

    /** Идентификаторы обмена из его атрибутов. */
    public static Map<String, String> ids(final ServerWebExchange exchange) {
        Map<String, String> ids = new LinkedHashMap<>(4);
        for (String key : KEYS) {
            Object value = exchange.getAttribute(key);
            if (value instanceof String text) {
                ids.put(key, text);
            }
        }
        return Collections.unmodifiableMap(ids);
    }

    /** Идентификаторы из Reactor Context, а если их там нет — из MDC текущего потока. */
    @SuppressWarnings("unchecked")
    public static Map<String, String> ids(final ContextView context) {
        if (context.hasKey(CONTEXT_KEY)) {
            Object value = context.get(CONTEXT_KEY);
            if (value instanceof Map<?, ?> map) {
                return (Map<String, String>) map;
            }
        }
        return fromMdc();
    }

    public static Context write(final Context context, final Map<String, String> ids) {
        return ids.isEmpty() ? context : context.put(CONTEXT_KEY, ids);
    }

    /** Идентификаторы из MDC: за пределами запроса (фоновая задача) их может не быть. */
    public static Map<String, String> fromMdc() {
        Map<String, String> ids = new LinkedHashMap<>(4);
        for (String key : KEYS) {
            String value = ThreadContext.get(key);
            if (value != null) {
                ids.put(key, value);
            }
        }
        return Collections.unmodifiableMap(ids);
    }

    /**
     * Выполняет действие с MDC обмена: запись в лог идёт на том потоке, который завершил обмен, и там MDC
     * может быть чужим или пустым. Прежнее содержимое MDC восстанавливается.
     */
    public static void withIds(final Map<String, String> ids, final Runnable action) {
        Map<String, String> current = ThreadContext.getImmutableContext();
        try {
            ThreadContext.clearMap();
            ThreadContext.putAll(ids);
            action.run();
        } finally {
            ThreadContext.clearMap();
            ThreadContext.putAll(current);
        }
    }

    private static void putIfPresent(final Map<String, String> ids, final String key, final String headerValue) {
        String value = Correlation.sanitize(headerValue);
        if (value != null) {
            ids.put(key, value);
        }
    }
}
