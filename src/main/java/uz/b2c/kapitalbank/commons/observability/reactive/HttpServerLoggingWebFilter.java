package uz.b2c.kapitalbank.commons.observability.reactive;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.status.StatusLogger;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.ErrorResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.ForwardedHeaders;
import uz.b2c.kapitalbank.commons.observability.HttpLogFields;
import uz.b2c.kapitalbank.commons.observability.HttpLogMessage;
import uz.b2c.kapitalbank.commons.observability.HttpLogOutcome;
import uz.b2c.kapitalbank.commons.observability.HttpLogSettings;
import uz.b2c.kapitalbank.commons.observability.HttpLogSink;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Одна запись в лог на входящий запрос реактивного сервиса (WebFlux, Spring Cloud Gateway): метод, путь, маршрут,
 * статус, время, размеры и разрешённые заголовки. Поля и уровни те же, что у сервлетного
 * {@code HttpServerLoggingFilter}, поэтому формат записи в stdout и в Kafka-топике не зависит от транспорта.
 * <p>
 * Тела запроса и ответа (замаскированные, не больше max-body-bytes) попадают в запись всегда при 4xx, 5xx и
 * исключении, а у успешных обменов — только при {@code bodies=ALWAYS}. Целиком тела не буферизуются: байты
 * копируются по мере прохождения ({@link CapturingServerHttpRequest}, {@link CapturingServerHttpResponse}),
 * поэтому проксирование больших файлов через gateway не растёт по памяти.
 * <p>
 * Ограничение реактивной модели: тело ответа, которое пишет {@code WebExceptionHandler} уже за пределами цепочки
 * фильтров (необработанное исключение дошло до обработчика Spring Boot), в запись не попадает — в ней остаются
 * статус и {@code error.type}. Тела ошибок, которые сервис формирует сам внутри цепочки (как это делает gateway),
 * и тела ошибок внешних систем, которые gateway проксирует, захватываются полностью.
 */
public class HttpServerLoggingWebFilter implements WebFilter, Ordered {

    static final String LOGGER_NAME = "observability.http.in";
    private static final int DEFAULT_STATUS = 200;

    private final HttpLogSettings settings;
    private final HttpLogSink sink;
    private final Function<ServerWebExchange, String> routes;
    private final int order;

    public HttpServerLoggingWebFilter(final HttpLogSettings settings, final int order) {
        this(settings, HttpLogSink.logger(LOGGER_NAME), WebFluxRoutes::of, order);
    }

    public HttpServerLoggingWebFilter(final HttpLogSettings settings,
                                      final Function<ServerWebExchange, String> routes, final int order) {
        this(settings, HttpLogSink.logger(LOGGER_NAME), routes, order);
    }

    public HttpServerLoggingWebFilter(final HttpLogSettings settings, final HttpLogSink sink,
                                      final Function<ServerWebExchange, String> routes, final int order) {
        this.settings = settings;
        this.sink = sink;
        this.routes = routes;
        this.order = order;
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        // при уровне WARN фильтр продолжает работать, чтобы записать 4xx, 5xx и исключения
        if (!sink.isEnabled(Level.WARN) || settings.isExcluded(path)) {
            return chain.filter(exchange);
        }
        long start = System.nanoTime();
        // статус ещё неизвестен, а тело ошибки нужно всегда, поэтому начало тел копится у каждого обмена
        CapturingServerHttpRequest request = new CapturingServerHttpRequest(exchange.getRequest(), settings.maxBodyBytes());
        CapturingServerHttpResponse response = new CapturingServerHttpResponse(exchange.getResponse(), settings.maxBodyBytes());
        ServerWebExchange captured = exchange.mutate().request(request).response(response).build();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean logged = new AtomicBoolean();
        return chain.filter(captured)
            .doOnError(failure::set)
            // успех: к этому моменту тело ответа уже записано; отмена (клиент отключился): пишется то, что есть
            .doFinally(signal -> {
                if (logged.compareAndSet(false, true)) {
                    log(captured, request, response, failure.get(), start);
                }
            });
    }

    private void log(final ServerWebExchange exchange, final CapturingServerHttpRequest request,
                     final CapturingServerHttpResponse response, final Throwable failure, final long start) {
        try {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Throwable cause = failure == null ? null : Exceptions.unwrap(failure);
            int status = statusOf(response.getStatusCode(), cause);
            // исключение, которое не стало ошибочным статусом, — всегда ERROR; остальное — по статусу
            Level level = HttpLogOutcome.levelOf(cause != null && status < HttpLogOutcome.CLIENT_ERROR, status);
            if (sink.isEnabled(level)) {
                HttpLogMessage message = buildMessage(exchange, request, response, cause, status, durationMs);
                ReactiveCorrelation.withIds(ReactiveCorrelation.ids(exchange), () -> sink.log(level, message));
            }
        } catch (RuntimeException | LinkageError | AssertionError e) {
            // сбой логирования не должен менять ответ клиенту
            StatusLogger.getLogger().warn("HTTP in logging failed", e);
        }
    }

    /**
     * Статус записи: у исключения со статусом ({@code ResponseStatusException} — в том числе 404 без маршрута
     * у gateway) — его статус, у прочих исключений — уже выставленный статус ответа или 500.
     */
    static int statusOf(final HttpStatusCode set, final Throwable cause) {
        if (cause instanceof ErrorResponse errorResponse) {
            return errorResponse.getStatusCode().value();
        }
        if (set != null) {
            return set.value();
        }
        return cause != null ? HttpLogOutcome.SERVER_ERROR : DEFAULT_STATUS;
    }

    private HttpLogMessage buildMessage(final ServerWebExchange exchange, final CapturingServerHttpRequest request,
                                        final CapturingServerHttpResponse response, final Throwable cause,
                                        final int status, final long durationMs) {
        ServerHttpRequest original = request.getDelegate();
        HttpHeaders headers = request.getHeaders();
        UnaryOperator<String> header = headers::getFirst;
        String method = request.getMethod().name();
        String outcome = cause != null ? "FAILED (" + cause.getClass().getSimpleName() + ")" : String.valueOf(status);
        // в пути бывает номер карты (например, recipient-info/{processingKey}), поэтому путь маскируется
        String fullPath = LogTextMasker.maskPath(request.getPath().value());
        String path = LogTextMasker.maskPath(request.getPath().pathWithinApplication().value());
        String route = routes.apply(exchange);
        String contextPath = request.getPath().contextPath().value();
        String fullRoute = route == null || contextPath.isEmpty() ? route : contextPath + route;
        String summary = "HTTP in " + HttpLogOutcome.summaryMethod(method) + " " + path
            + " -> " + outcome + " in " + durationMs + " ms";
        String errorType = cause != null ? HttpLogOutcome.errorType(cause)
            : status >= HttpLogOutcome.SERVER_ERROR ? String.valueOf(status) : null;

        // имена полей — OpenTelemetry semantic conventions (HTTP server); свои поля — под префиксом uz.kapitalbank.
        HttpLogMessage message = new HttpLogMessage(summary)
            .field("http.request.method", HttpLogSettings.otelMethod(method))
            .field("http.request.method_original",
                HttpLogSettings.knownMethod(method) ? null : LogTextMasker.maskOrPlaceholder(method))
            .field("url.scheme", ForwardedHeaders.scheme(header, original.getURI().getScheme()))
            .field("url.path", fullPath)
            .field("url.query", HttpLogSettings.redactQuery(original.getURI().getRawQuery()))
            .field("http.route", fullRoute)
            .field("server.address", ForwardedHeaders.host(header, hostOf(original.getLocalAddress())))
            .field("server.port", ForwardedHeaders.port(header, portOf(original.getLocalAddress()),
                original.getURI().getScheme()))
            .field("client.address", ForwardedHeaders.client(header, hostOf(original.getRemoteAddress())))
            .field("user_agent.original", userAgent(headers))
            .field("http.response.status_code", status)
            .field(HttpLogFields.DURATION_MS, durationMs)
            // error.type по OpenTelemetry: класс исключения, а без него у 5xx — код статуса строкой
            .field("error.type", errorType);
        // User-Agent уже есть в user_agent.original: в http.request.header.* не дублируется
        List<String> headerNames = new ArrayList<>(headers.keySet());
        headerNames.removeIf(HttpHeaders.USER_AGENT::equalsIgnoreCase);
        settings.addRequestHeaders(message, headerNames, headers::get);
        // прежний формат для Kafka-топика (rc1/rc2), порядок полей — как раньше
        message.legacy("http.direction", "in")
            .legacy("http.request.method", method)
            .legacy("url.path", path)
            .legacy("http.route", route)
            .legacy("http.response.status_code", status)
            .legacy("event.duration_ms", durationMs)
            .legacy("http.request.headers", settings.renderHeaders(headers.keySet(), headers::getFirst))
            .legacy("error.type", cause == null ? null : cause.getClass().getName());

        if (settings.includeBodies(status, cause != null, request.getPath().pathWithinApplication().value())) {
            addBodies(message, request, response, headers, status);
        }
        return message;
    }

    private void addBodies(final HttpLogMessage message, final CapturingServerHttpRequest request,
                           final CapturingServerHttpResponse response, final HttpHeaders headers, final int status) {
        String requestBody = settings.renderBody(request.capture(), headers.getFirst(HttpHeaders.CONTENT_TYPE));
        long requestBytes = request.capture().total();
        long declaredRequest = headers.getContentLength();
        // http.request.body.size — байты по сети (Content-Length); сколько прочитало приложение — своё поле
        message.field("http.request.body.size", declaredRequest >= 0 ? declaredRequest : null)
            .field("http.request.body.content", requestBody)
            .field(HttpLogFields.REQUEST_BODY_APP_SIZE, requestBytes > 0 ? requestBytes : null);
        message.legacy("http.request.body.bytes", requestBytes > 0 ? requestBytes : null)
            .legacy("http.request.body.content", requestBody);

        String responseBody = settings.renderBody(response.capture(),
            response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
        long responseBytes = response.capture().total();
        long declaredResponse = response.declaredLength();
        message.field("http.response.body.size", declaredResponse >= 0 ? declaredResponse : null)
            .field("http.response.body.content", responseBody)
            .field(HttpLogFields.RESPONSE_BODY_APP_SIZE, responseBytes)
            .field(HttpLogFields.ERROR_CODE,
                status >= HttpLogOutcome.CLIENT_ERROR ? HttpLogSettings.errorCode(responseBody) : null);
        message.legacy("http.response.body.bytes", responseBytes)
            .legacy("http.response.body.content", responseBody);
    }

    private static String userAgent(final HttpHeaders headers) {
        String agent = headers.getFirst(HttpHeaders.USER_AGENT);
        return agent == null || agent.isEmpty() ? null : LogTextMasker.maskOrPlaceholder(agent);
    }

    /** Хост соединения: адрес без имени, если DNS не разрешён. */
    private static String hostOf(final InetSocketAddress address) {
        if (address == null) {
            return null;
        }
        return address.getAddress() != null ? address.getAddress().getHostAddress() : address.getHostString();
    }

    private static Integer portOf(final InetSocketAddress address) {
        return address == null || address.getPort() <= 0 ? null : address.getPort();
    }
}
