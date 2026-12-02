package uz.b2c.kapitalbank.commons.observability;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpServerLoggingWebFilter;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Запись о входящем запросе реактивного сервиса: те же поля и уровни, что у сервлетного фильтра,
 * тела не буферизуются целиком, ПДн замаскированы.
 */
class HttpServerLoggingWebFilterTest {

    private final HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();

    private HttpServerLoggingWebFilter filter(final List<String> bodyPaths) {
        return filter(bodyPaths, exchange -> "/internal/v1/cards/{id}");
    }

    private HttpServerLoggingWebFilter filter(final List<String> bodyPaths,
                                              final Function<ServerWebExchange, String> routes) {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setBodies(HttpLogProperties.Bodies.ALWAYS);
        properties.setBodyPaths(bodyPaths);
        properties.setMaxBodyBytes(256);
        return new HttpServerLoggingWebFilter(new HttpLogSettings(properties), sink, routes, 0);
    }

    /** Цепочка, которая вычитывает тело запроса и отвечает своим телом, как это делает сервис. */
    private static WebFilterChain echo(final String responseBody, final HttpStatus status) {
        return exchange -> DataBufferUtils.join(exchange.getRequest().getBody())
            .doOnNext(DataBufferUtils::release)
            .then(Mono.defer(() -> {
                exchange.getResponse().setStatusCode(status);
                exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
                DataBuffer buffer = DefaultDataBufferFactory.sharedInstance
                    .wrap(responseBody.getBytes(StandardCharsets.UTF_8));
                return exchange.getResponse().writeWith(Mono.just(buffer));
            }));
    }

    @Test
    void logsMaskedBodiesRouteAndOnlyAllowedHeaders() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .post("/internal/v1/uzcard/cards/registration?pan=8600510343218413")
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header(HttpHeaders.AUTHORIZATION, "Bearer token")
            .header("UserPinfl", "31234567890123")
            .header(Correlation.CORRELATION_ID, "c-1")
            .body("{\"pan\":\"8600510343218413\",\"expiry\":\"2812\"}"));

        filter(List.of("/internal/**")).filter(exchange, echo("{\"id\":7}", HttpStatus.OK)).block();

        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("{\"id\":7}");
        HttpLogMessage message = sink.single(Level.INFO);
        assertThat(message.getFormattedMessage())
            .startsWith("HTTP in POST /internal/v1/uzcard/cards/registration -> 200 in ");
        assertThat(message.get("http.request.body.content"))
            .isEqualTo("{\"pan\":\"860051******8413\",\"expiry\":\"***\"}");
        assertThat(message.get("http.response.body.content")).isEqualTo("{\"id\":7}");
        assertThat(message.get("http.route")).isEqualTo("/internal/v1/cards/{id}");
        // значения query скрыты, ключ замаскирован
        assertThat(message.get("url.query").toString()).contains("REDACTED").doesNotContain("8600510343218413");
        assertThat(message.get("http.request.header.correlationid")).isEqualTo("[c-1]");
        assertThat(message.getData().keySet()).noneMatch(key -> key.contains("authorization"));
        assertThat(message.getData().toString()).doesNotContain("31234567890123");
        // прежний формат для Kafka-топика
        assertThat(message.legacyFields()).containsEntry("http.direction", "in");
    }

    @Test
    void largeBodiesPassThroughCompletelyButOnlyHeadIsCaptured() {
        String requestBody = "a".repeat(100_000);
        String responseBody = "b".repeat(200_000);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .post("/internal/v1/big")
            .header(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
            .body(requestBody));

        filter(List.of("/internal/**")).filter(exchange, echo(responseBody, HttpStatus.OK)).block();

        assertThat(exchange.getResponse().getBodyAsString().block()).hasSize(responseBody.length());
        HttpLogMessage message = sink.single(Level.INFO);
        // в запись идут только тип и размер, но размеры — полные
        assertThat(message.getData().get(HttpLogFields.REQUEST_BODY_APP_SIZE)).isEqualTo(100_000L);
        assertThat(message.getData().get(HttpLogFields.RESPONSE_BODY_APP_SIZE)).isEqualTo(200_000L);
        assertThat(message.get("http.request.body.content").toString()).contains("100000 bytes");
    }

    @Test
    void clientErrorIsWarnWithBodiesEvenWhenSuccessBodiesAreOff() {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setMaxBodyBytes(256);
        HttpServerLoggingWebFilter onError = new HttpServerLoggingWebFilter(new HttpLogSettings(properties), sink,
            exchange -> null, 0);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/pay"));

        onError.filter(exchange, echo("{\"code\":\"CARD_BLOCKED\"}", HttpStatus.BAD_REQUEST)).block();

        HttpLogMessage message = sink.single(Level.WARN);
        assertThat(message.get("http.response.status_code")).isEqualTo("400");
        assertThat(message.get("http.response.body.content")).isEqualTo("{\"code\":\"CARD_BLOCKED\"}");
        assertThat(message.get(HttpLogFields.ERROR_CODE)).isEqualTo("CARD_BLOCKED");
        // error.type по OpenTelemetry у входящих запросов — только у 5xx и исключений, как у сервлетного фильтра
        assertThat(message.get("error.type")).isNull();
    }

    @Test
    void responseStatusExceptionKeepsItsStatusAndErrorType() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/unknown"));
        WebFilterChain chain = ignored -> Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> filter(List.of("/**")).filter(exchange, chain).block())
            .isInstanceOf(ResponseStatusException.class);

        // 404 без маршрута у gateway — это ResponseStatusException, а не 500
        HttpLogMessage message = sink.single(Level.WARN);
        assertThat(message.get("http.response.status_code")).isEqualTo("404");
        assertThat(message.get("error.type")).isEqualTo(ResponseStatusException.class.getName());
    }

    @Test
    void unhandledExceptionIsErrorWithStatus500() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/pay"));
        WebFilterChain chain = ignored -> Mono.error(new IllegalStateException("boom"));

        assertThatThrownBy(() -> filter(List.of("/**")).filter(exchange, chain).block())
            .isInstanceOf(IllegalStateException.class);

        HttpLogMessage message = sink.single(Level.ERROR);
        assertThat(message.get("http.response.status_code")).isEqualTo("500");
        assertThat(message.get("error.type")).isEqualTo(IllegalStateException.class.getName());
        assertThat(message.getFormattedMessage()).contains("FAILED (IllegalStateException)");
    }

    @Test
    void excludedPathsAreNotLoggedAtAll() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/health"));

        filter(List.of("/**")).filter(exchange, echo("{\"status\":\"UP\"}", HttpStatus.OK)).block();

        assertThat(sink.events).isEmpty();
    }

    @Test
    void streamedResponseIsCapturedAndForwardedUnchanged() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/internal/v1/stream"));
        WebFilterChain chain = ex -> {
            ex.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
            Flux<DataBuffer> parts = Flux.just("{\"phone\":\"", "998901234567", "\"}")
                .map(part -> DefaultDataBufferFactory.sharedInstance.wrap(part.getBytes(StandardCharsets.UTF_8)));
            return ex.getResponse().writeAndFlushWith(parts.map(Flux::just));
        };

        filter(List.of("/internal/**")).filter(exchange, chain).block();

        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("{\"phone\":\"998901234567\"}");
        // телефон в собранном из частей теле замаскирован
        assertThat(sink.single(Level.INFO).get("http.response.body.content").toString())
            .doesNotContain("998901234567");
    }
}
