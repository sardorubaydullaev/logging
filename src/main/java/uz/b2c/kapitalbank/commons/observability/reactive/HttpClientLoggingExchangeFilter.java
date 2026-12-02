package uz.b2c.kapitalbank.commons.observability.reactive;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.status.StatusLogger;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.BodyCapture;
import uz.b2c.kapitalbank.commons.observability.HttpLogFields;
import uz.b2c.kapitalbank.commons.observability.HttpLogMessage;
import uz.b2c.kapitalbank.commons.observability.HttpLogOutcome;
import uz.b2c.kapitalbank.commons.observability.HttpLogSettings;
import uz.b2c.kapitalbank.commons.observability.HttpLogSink;
import uz.b2c.kapitalbank.commons.observability.UriTarget;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Одна запись в лог на исходящий вызов WebClient — реактивный аналог {@code HttpClientLoggingInterceptor}
 * с теми же полями, поэтому записи об исходящих вызовах сервлетных и реактивных сервисов выглядят одинаково.
 * <p>
 * Тела не вычитываются заранее: тело запроса копируется по мере отправки, тело ответа — по мере чтения
 * приложением, и запись пишется, когда ответ прочитан (или освобождён). У успешного ответа при
 * {@code bodies=ON_ERROR} тело ответа даже не копируется.
 * <p>
 * Проксирование самого gateway идёт мимо WebClient, через Netty: для него запись пишет
 * {@code GatewayUpstreamLoggingFilter}.
 */
public class HttpClientLoggingExchangeFilter implements ExchangeFilterFunction, Ordered {

    static final String LOGGER_NAME = "observability.http.out";

    private final HttpLogSettings settings;
    private final HttpLogSink sink;

    public HttpClientLoggingExchangeFilter(final HttpLogSettings settings) {
        this(settings, HttpLogSink.logger(LOGGER_NAME));
    }

    public HttpClientLoggingExchangeFilter(final HttpLogSettings settings, final HttpLogSink sink) {
        this.settings = settings;
        this.sink = sink;
    }

    @Override
    public int getOrder() {
        // последним в цепочке: в лог попадают заголовки, уже добавленные другими фильтрами
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public Mono<ClientResponse> filter(final ClientRequest request, final ExchangeFunction next) {
        String path = request.url().getPath();
        // при уровне WARN фильтр продолжает работать, чтобы записать ошибки и 5xx
        if (!sink.isEnabled(Level.WARN) || settings.isExcluded(path)) {
            return next.exchange(request);
        }
        return Mono.deferContextual(context -> {
            Exchange exchange = new Exchange(ReactiveCorrelation.ids(context));
            ClientRequest captured = exchange.capture(request);
            return next.exchange(captured)
                .map(response -> exchange.onResponse(captured, response, path))
                .doOnError(error -> exchange.write(captured, null, error))
                .doOnCancel(() -> exchange.write(captured, null,
                    new CancellationException("WebClient exchange cancelled")));
        });
    }

    /** Состояние одного вызова: захваты тел, идентификаторы корреляции и защита от повторной записи. */
    private final class Exchange {

        private final Map<String, String> ids;
        private final long start = System.nanoTime();
        private final AtomicBoolean logged = new AtomicBoolean();
        private final BodyCapture requestBody = new BodyCapture(settings.maxBodyBytes());
        private volatile BodyCapture responseBody;
        private volatile String responseContentType;
        private volatile long responseDeclaredLength = -1;

        Exchange(final Map<String, String> ids) {
            this.ids = ids;
        }

        /** Подменяет тело запроса на то же тело с копированием первых байт. */
        ClientRequest capture(final ClientRequest request) {
            BodyInserter<?, ? super ClientHttpRequest> body = request.body();
            return ClientRequest.from(request)
                .body((outputMessage, context) ->
                    body.insert(new CapturingClientHttpRequest(outputMessage, requestBody), context))
                .build();
        }

        ClientResponse onResponse(final ClientRequest request, final ClientResponse response, final String path) {
            int status = response.statusCode().value();
            // статус уже известен: у успешного ответа без bodies=ALWAYS тело ответа даже не копируется
            if (!settings.includeBodies(status, false, path)) {
                write(request, status, null);
                return response;
            }
            BodyCapture capture = new BodyCapture(settings.maxBodyBytes());
            responseBody = capture;
            responseContentType = response.headers().asHttpHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
            responseDeclaredLength = response.headers().asHttpHeaders().getContentLength();
            return response.mutate()
                .body(body -> body
                    .doOnNext(buffer -> DataBuffers.capture(capture, buffer))
                    .doFinally(signal -> write(request, status, null)))
                .build();
        }

        void write(final ClientRequest request, final Integer status, final Throwable failure) {
            if (!logged.compareAndSet(false, true)) {
                return;
            }
            try {
                Throwable cause = failure == null ? null : Exceptions.unwrap(failure);
                Level level = HttpLogOutcome.levelOf(cause != null, status == null ? 0 : status);
                if (sink.isEnabled(level)) {
                    HttpLogMessage message = buildMessage(request, this, status, cause,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                    ReactiveCorrelation.withIds(ids, () -> sink.log(level, message));
                }
            } catch (RuntimeException | LinkageError | AssertionError e) {
                // вызывается и при чтении тела ответа: сбой логирования не должен подменять результат вызова
                StatusLogger.getLogger().warn("HTTP out logging failed", e);
            }
        }
    }

    private HttpLogMessage buildMessage(final ClientRequest request, final Exchange exchange, final Integer status,
                                        final Throwable cause, final long durationMs) {
        URI uri = request.url();
        // без учётных данных из user@host; хост берётся и тогда, когда URI его не разобрал (my_partner:8080)
        String host = UriTarget.host(uri);
        int explicitPort = UriTarget.explicitPort(uri);
        String origin = uri.getScheme() + "://" + host + (explicitPort < 0 ? "" : ":" + explicitPort);
        // номер карты в пути маскируется; в message и прежнем формате — без query
        String target = origin + LogTextMasker.maskPath(uri.getRawPath());
        String query = HttpLogSettings.redactQuery(uri.getRawQuery());
        String outcome = cause != null ? "FAILED (" + cause.getClass().getSimpleName() + ")" : String.valueOf(status);
        String method = request.method().name();
        String summary = "HTTP out " + HttpLogOutcome.summaryMethod(method) + " " + target
            + " -> " + outcome + " in " + durationMs + " ms";
        HttpHeaders headers = request.headers();

        // имена полей — OpenTelemetry semantic conventions (HTTP client); свои поля — под префиксом uz.kapitalbank.
        HttpLogMessage message = new HttpLogMessage(summary)
            .field("http.request.method", HttpLogSettings.otelMethod(method))
            .field("http.request.method_original",
                HttpLogSettings.knownMethod(method) ? null : LogTextMasker.maskOrPlaceholder(method))
            // url.full по OpenTelemetry: query с ключами, значения скрыты (REDACTED)
            .field("url.full", query == null ? target : target + "?" + query)
            .field("server.address", UriTarget.serverAddress(host))
            .field("server.port", explicitPort >= 0 ? Integer.valueOf(explicitPort) : UriTarget.defaultPort(uri))
            .field("http.response.status_code", status)
            .field(HttpLogFields.DURATION_MS, durationMs)
            // error.type по OpenTelemetry: класс исключения, а без него у 4xx и 5xx — код статуса строкой
            .field("error.type", cause != null ? HttpLogOutcome.errorType(cause)
                : status != null && status >= HttpLogOutcome.CLIENT_ERROR ? String.valueOf(status) : null);
        settings.addRequestHeaders(message, headers.keySet(), headers::get);
        // прежний формат для Kafka-топика (rc1/rc2), порядок полей — как раньше
        message.legacy("http.direction", "out")
            .legacy("http.request.method", request.method())
            .legacy("url.full", target)
            .legacy("http.response.status_code", status)
            .legacy("event.duration_ms", durationMs)
            .legacy("http.request.headers", settings.renderHeaders(headers.keySet(), headers::getFirst))
            .legacy("error.type", cause == null ? null : cause.getClass().getName());

        if (settings.includeBodies(status, cause != null, uri.getPath())) {
            addBodies(message, exchange, headers, status);
        }
        return message;
    }

    private void addBodies(final HttpLogMessage message, final Exchange exchange, final HttpHeaders headers,
                           final Integer status) {
        long requestBytes = exchange.requestBody.total();
        String requestBody = settings.renderBody(exchange.requestBody, headers.getFirst(HttpHeaders.CONTENT_TYPE));
        long declared = headers.getContentLength();
        // тело исходящего запроса уходит как есть: его длина — это и есть байты по сети.
        // Long.valueOf обязателен: во вложенном тернарнике с long и null значение распаковывается и даёт NPE
        Long bodySize = declared >= 0 ? Long.valueOf(declared)
            : requestBytes > 0 ? Long.valueOf(requestBytes) : null;
        message.field("http.request.body.size", bodySize)
            .field("http.request.body.content", requestBody);
        message.legacy("http.request.body.bytes", requestBytes > 0 ? requestBytes : null)
            .legacy("http.request.body.content", requestBody);

        BodyCapture responseBody = exchange.responseBody;
        if (responseBody != null) {
            String rendered = settings.renderBody(responseBody, exchange.responseContentType);
            long read = responseBody.total();
            // по сети — Content-Length ответа; сколько прочитало приложение (после распаковки) — своё поле
            message.field("http.response.body.size",
                    exchange.responseDeclaredLength >= 0 ? exchange.responseDeclaredLength : null)
                .field("http.response.body.content", rendered)
                .field(HttpLogFields.RESPONSE_BODY_APP_SIZE, read)
                .field(HttpLogFields.ERROR_CODE,
                    status != null && status >= HttpLogOutcome.CLIENT_ERROR ? HttpLogSettings.errorCode(rendered) : null);
            message.legacy("http.response.body.bytes", read)
                .legacy("http.response.body.content", rendered);
        }
    }
}
