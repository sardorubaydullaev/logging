package uz.b2c.kapitalbank.commons.observability.gateway;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.status.StatusLogger;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.HttpLogFields;
import uz.b2c.kapitalbank.commons.observability.HttpLogMessage;
import uz.b2c.kapitalbank.commons.observability.HttpLogOutcome;
import uz.b2c.kapitalbank.commons.observability.HttpLogSettings;
import uz.b2c.kapitalbank.commons.observability.HttpLogSink;
import uz.b2c.kapitalbank.commons.observability.UriTarget;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;
import uz.b2c.kapitalbank.commons.observability.reactive.ReactiveCorrelation;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Одна запись в лог на проксированный вызов внешней системы: куда ушёл запрос, по какому маршруту, с каким
 * статусом и за какое время. Проксирование gateway идёт мимо WebClient и RestTemplate — его выполняет
 * {@code NettyRoutingFilter}, поэтому без этого фильтра записи об исходящих вызовах у gateway не было бы вовсе.
 * <p>
 * Фильтр стоит прямо перед {@code NettyRoutingFilter} ({@code LOWEST_PRECEDENCE - 1}), поэтому в длительность
 * попадает только вызов внешней системы, без времени предикатов и фильтров самого gateway.
 * <p>
 * Тела в эту запись не пишутся: тело запроса и тело ответа проходят через обмен целиком и попадают в запись
 * {@code HTTP in} того же обмена — копировать их второй раз незачем. Найти обе записи можно по correlationId.
 */
public class GatewayUpstreamLoggingFilter implements GlobalFilter, Ordered {

    static final String LOGGER_NAME = "observability.http.out";

    private final HttpLogSettings settings;
    private final HttpLogSink sink;

    public GatewayUpstreamLoggingFilter(final HttpLogSettings settings) {
        this(settings, HttpLogSink.logger(LOGGER_NAME));
    }

    public GatewayUpstreamLoggingFilter(final HttpLogSettings settings, final HttpLogSink sink) {
        this.settings = settings;
        this.sink = sink;
    }

    @Override
    public int getOrder() {
        // прямо перед NettyRoutingFilter (LOWEST_PRECEDENCE), который и выполняет проксирование
        return Ordered.LOWEST_PRECEDENCE - 1;
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final GatewayFilterChain chain) {
        URI upstream = GatewayRoutes.upstream(exchange);
        // при уровне WARN фильтр продолжает работать, чтобы записать ошибки и 5xx
        if (upstream == null || !sink.isEnabled(Level.WARN) || settings.isExcluded(upstream.getPath())) {
            return chain.filter(exchange);
        }
        long start = System.nanoTime();
        Map<String, String> ids = ReactiveCorrelation.ids(exchange);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean logged = new AtomicBoolean();
        return chain.filter(exchange)
            .doOnError(failure::set)
            .doOnCancel(() -> failure.compareAndSet(null, new CancellationException("upstream exchange cancelled")))
            .doFinally(signal -> {
                if (logged.compareAndSet(false, true)) {
                    log(exchange, upstream, ids, failure.get(), start);
                }
            });
    }

    private void log(final ServerWebExchange exchange, final URI upstream, final Map<String, String> ids,
                     final Throwable failure, final long start) {
        try {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Throwable cause = failure == null ? null : Exceptions.unwrap(failure);
            HttpStatusCode set = exchange.getResponse().getStatusCode();
            // статус проксированного ответа ставит NettyRoutingFilter; при обрыве вызова его нет
            Integer status = set == null ? null : set.value();
            Level level = HttpLogOutcome.levelOf(cause != null, status == null ? 0 : status);
            if (sink.isEnabled(level)) {
                HttpLogMessage message = buildMessage(exchange, upstream, status, cause, durationMs);
                ReactiveCorrelation.withIds(ids, () -> sink.log(level, message));
            }
        } catch (RuntimeException | LinkageError | AssertionError e) {
            // сбой логирования не должен менять ответ клиенту
            StatusLogger.getLogger().warn("HTTP out logging failed", e);
        }
    }

    private HttpLogMessage buildMessage(final ServerWebExchange exchange, final URI upstream, final Integer status,
                                        final Throwable cause, final long durationMs) {
        String host = UriTarget.host(upstream);
        int explicitPort = UriTarget.explicitPort(upstream);
        String origin = upstream.getScheme() + "://" + host + (explicitPort < 0 ? "" : ":" + explicitPort);
        // номер карты в пути маскируется; в message и прежнем формате — без query
        String target = origin + LogTextMasker.maskPath(upstream.getRawPath());
        String query = HttpLogSettings.redactQuery(upstream.getRawQuery());
        String method = exchange.getRequest().getMethod().name();
        String outcome = cause != null ? "FAILED (" + cause.getClass().getSimpleName() + ")" : String.valueOf(status);
        String summary = "HTTP out " + HttpLogOutcome.summaryMethod(method) + " " + target
            + " -> " + outcome + " in " + durationMs + " ms";
        HttpHeaders headers = exchange.getRequest().getHeaders();
        String route = GatewayRoutes.of(exchange);

        // имена полей — OpenTelemetry semantic conventions (HTTP client); свои поля — под префиксом uz.kapitalbank.
        HttpLogMessage message = new HttpLogMessage(summary)
            .field("http.request.method", HttpLogSettings.otelMethod(method))
            .field("http.request.method_original",
                HttpLogSettings.knownMethod(method) ? null : LogTextMasker.maskOrPlaceholder(method))
            // url.full по OpenTelemetry: query с ключами, значения скрыты (REDACTED)
            .field("url.full", query == null ? target : target + "?" + query)
            .field("server.address", UriTarget.serverAddress(host))
            .field("server.port", explicitPort >= 0 ? Integer.valueOf(explicitPort) : UriTarget.defaultPort(upstream))
            .field("http.route", route)
            .field(HttpLogFields.GATEWAY_ROUTE_ID, GatewayRoutes.routeId(exchange))
            .field("http.response.status_code", status)
            .field(HttpLogFields.DURATION_MS, durationMs)
            // error.type по OpenTelemetry: класс исключения, а без него у 4xx и 5xx — код статуса строкой
            .field("error.type", cause != null ? HttpLogOutcome.errorType(cause)
                : status != null && status >= HttpLogOutcome.CLIENT_ERROR ? String.valueOf(status) : null);
        settings.addRequestHeaders(message, headers.keySet(), headers::get);
        // прежний формат для Kafka-топика (rc1/rc2), порядок полей — как раньше
        message.legacy("http.direction", "out")
            .legacy("http.request.method", method)
            .legacy("url.full", target)
            .legacy("http.route", route)
            .legacy("http.response.status_code", status)
            .legacy("event.duration_ms", durationMs)
            .legacy("http.request.headers", settings.renderHeaders(headers.keySet(), headers::getFirst))
            .legacy("error.type", cause == null ? null : cause.getClass().getName());
        return message;
    }
}
