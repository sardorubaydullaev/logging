package uz.b2c.kapitalbank.commons.observability;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpClientLoggingExchangeFilter;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Запись об исходящем вызове WebClient: поля те же, что у интерцептора RestTemplate, тела маскируются,
 * а приложению ответ уходит неизменным.
 */
class HttpClientLoggingExchangeFilterTest {

    private final HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();

    private HttpClientLoggingExchangeFilter filter(final HttpLogProperties.Bodies bodies) {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setBodies(bodies);
        properties.setBodyPaths(List.of("/**"));
        properties.setMaxBodyBytes(256);
        return new HttpClientLoggingExchangeFilter(new HttpLogSettings(properties), sink);
    }

    private static ClientRequest post(final String url, final String body) {
        DataBuffer buffer = DefaultDataBufferFactory.sharedInstance.wrap(body.getBytes(StandardCharsets.UTF_8));
        return ClientRequest.create(HttpMethod.POST, URI.create(url))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header(Correlation.CORRELATION_ID, "c-1")
            .body(BodyInserters.fromDataBuffers(Flux.just(buffer)))
            .build();
    }

    /** Внешняя система, которая реально вычитывает тело запроса, как это делает Netty. */
    private static ExchangeFunction upstream(final ClientResponse response) {
        return request -> {
            MockClientHttpRequest sent = new MockClientHttpRequest(request.method(), request.url());
            return request.writeTo(sent, ExchangeStrategies.withDefaults()).then(Mono.just(response));
        };
    }

    @Test
    void logsErrorResponseWithMaskedBodiesAndRedactedQuery() {
        ClientRequest request = post("http://cards.svc:8080/v1/pay?pan=8600510343218413",
            "{\"pan\":\"8600510343218413\"}");
        ClientResponse upstreamResponse = ClientResponse.create(HttpStatus.BAD_GATEWAY)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .body("{\"code\":\"UPSTREAM_ERROR\",\"phone\":\"998901234567\"}")
            .build();

        ClientResponse response = filter(HttpLogProperties.Bodies.ON_ERROR)
            .filter(request, upstream(upstreamResponse)).block();
        String body = response.bodyToMono(String.class).block();

        // приложению тело уходит как есть, маскирование — только в логе
        assertThat(body).contains("998901234567");
        HttpLogMessage message = sink.single(Level.ERROR);
        assertThat(message.getFormattedMessage())
            .startsWith("HTTP out POST http://cards.svc:8080/v1/pay -> 502 in ");
        assertThat(message.get("url.full").toString()).contains("REDACTED").doesNotContain("8600510343218413");
        assertThat(message.get("server.address")).isEqualTo("cards.svc");
        assertThat(message.get("server.port")).isEqualTo("8080");
        assertThat(message.get("http.response.status_code")).isEqualTo("502");
        assertThat(message.get("error.type")).isEqualTo("502");
        assertThat(message.get("http.request.body.content")).isEqualTo("{\"pan\":\"860051******8413\"}");
        assertThat(message.get("http.response.body.content").toString()).doesNotContain("998901234567");
        assertThat(message.get(HttpLogFields.ERROR_CODE)).isEqualTo("UPSTREAM_ERROR");
        assertThat(message.get("http.request.header.correlationid")).isEqualTo("[c-1]");
        assertThat(message.legacyFields()).containsEntry("http.direction", "out");
    }

    @Test
    void successfulCallIsLoggedWithoutBodiesByDefault() {
        ClientResponse upstreamResponse = ClientResponse.create(HttpStatus.OK)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .body("{\"id\":7}")
            .build();

        ClientResponse response = filter(HttpLogProperties.Bodies.ON_ERROR)
            .filter(post("http://cards.svc/v1/pay", "{\"amount\":100}"), upstream(upstreamResponse)).block();
        assertThat(response.bodyToMono(String.class).block()).isEqualTo("{\"id\":7}");

        HttpLogMessage message = sink.single(Level.INFO);
        assertThat(message.get("http.response.status_code")).isEqualTo("200");
        assertThat(message.getData()).doesNotContainKey("http.response.body.content");
        assertThat(message.getData()).doesNotContainKey("http.request.body.content");
        // порт по умолчанию для схемы, как требует OpenTelemetry
        assertThat(message.get("server.port")).isEqualTo("80");
    }

    @Test
    void successfulCallWritesBodiesWhenBodiesAlways() {
        ClientResponse upstreamResponse = ClientResponse.create(HttpStatus.OK)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .body("{\"phone\":\"998901234567\"}")
            .build();

        ClientResponse response = filter(HttpLogProperties.Bodies.ALWAYS)
            .filter(post("http://cards.svc/v1/pay", "{\"amount\":100}"), upstream(upstreamResponse)).block();
        response.bodyToMono(String.class).block();

        HttpLogMessage message = sink.single(Level.INFO);
        assertThat(message.get("http.request.body.content")).isEqualTo("{\"amount\":100}");
        assertThat(message.get("http.response.body.content").toString()).doesNotContain("998901234567");
    }

    @Test
    void failedCallIsLoggedOnceWithErrorType() {
        ExchangeFunction broken = request -> Mono.error(new java.net.ConnectException("connection refused"));

        assertThatThrownBy(() -> filter(HttpLogProperties.Bodies.ON_ERROR)
            .filter(post("http://cards.svc/v1/pay", "{}"), broken).block())
            .hasRootCauseInstanceOf(java.net.ConnectException.class);

        HttpLogMessage message = sink.single(Level.ERROR);
        assertThat(message.get("error.type")).isEqualTo(java.net.ConnectException.class.getName());
        assertThat(message.getData()).doesNotContainKey("http.response.status_code");
    }

    @Test
    void getWithoutBodyIsLogged() {
        ClientRequest request = ClientRequest.create(HttpMethod.GET, URI.create("http://cards.svc/v1/cards"))
            .header(Correlation.CORRELATION_ID, "c-1")
            .build();

        ClientResponse response = filter(HttpLogProperties.Bodies.ALWAYS)
            .filter(request, upstream(ClientResponse.create(HttpStatus.OK).build())).block();
        response.releaseBody().block();

        HttpLogMessage message = sink.single(Level.INFO);
        assertThat(message.get("http.response.status_code")).isEqualTo("200");
        assertThat(message.getData()).doesNotContainKey("http.request.body.content");
        assertThat(message.getData()).doesNotContainKey("http.request.body.size");
    }

    @Test
    void excludedPathsAreNotLogged() {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setExcludePaths(List.of("/internal/token/**"));
        HttpClientLoggingExchangeFilter filter =
            new HttpClientLoggingExchangeFilter(new HttpLogSettings(properties), sink);

        filter.filter(post("http://auth.svc/internal/token/check", "{}"),
            upstream(ClientResponse.create(HttpStatus.OK).build())).block();

        assertThat(sink.events).isEmpty();
    }
}
