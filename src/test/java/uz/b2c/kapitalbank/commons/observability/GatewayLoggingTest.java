package uz.b2c.kapitalbank.commons.observability;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayCorrelationHeadersFilter;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayRoutes;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayUpstreamLoggingFilter;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Проксирование Spring Cloud Gateway идёт мимо WebClient и RestTemplate, поэтому запись об исходящем вызове
 * и передачу корреляции во внешнюю систему делают фильтры gateway.
 */
class GatewayLoggingTest {

    private final HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();

    private GatewayUpstreamLoggingFilter filter() {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setMaxBodyBytes(256);
        return new GatewayUpstreamLoggingFilter(new HttpLogSettings(properties), sink);
    }

    private static MockServerWebExchange routed(final String path, final String upstream, final String matchedPath) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post(path)
            .header(Correlation.CORRELATION_ID, "c-1")
            .header(HttpHeaders.AUTHORIZATION, "Bearer token"));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR, URI.create(upstream));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR, matchedPath);
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, Route.async()
            .id("cards-service")
            .uri(URI.create("http://cards.svc:8080"))
            .predicate(ignored -> true)
            .build());
        exchange.getAttributes().put(Correlation.CORRELATION_ID, "c-1");
        exchange.getAttributes().put(Correlation.CLIENT_DEVICE_ID, "cd-1");
        return exchange;
    }

    @Test
    void proxiedCallIsLoggedWithRouteAndRedactedQuery() {
        MockServerWebExchange exchange =
            routed("/api/cards/pay", "http://cards.svc:8080/v1/pay?pan=8600510343218413", "/api/cards/**");
        GatewayFilterChain chain = ex -> {
            ex.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
            return Mono.empty();
        };

        filter().filter(exchange, chain).block();

        HttpLogMessage message = sink.single(Level.ERROR);
        assertThat(message.getFormattedMessage())
            .startsWith("HTTP out POST http://cards.svc:8080/v1/pay -> 502 in ");
        assertThat(message.get("url.full").toString()).contains("REDACTED").doesNotContain("8600510343218413");
        assertThat(message.get("server.address")).isEqualTo("cards.svc");
        assertThat(message.get("server.port")).isEqualTo("8080");
        assertThat(message.get("http.route")).isEqualTo("/api/cards/**");
        assertThat(message.get(HttpLogFields.GATEWAY_ROUTE_ID)).isEqualTo("cards-service");
        assertThat(message.get("http.response.status_code")).isEqualTo("502");
        assertThat(message.get("error.type")).isEqualTo("502");
        // учётные данные в запись не идут
        assertThat(message.getData().keySet()).noneMatch(key -> key.contains("authorization"));
        assertThat(message.get("http.request.header.correlationid")).isEqualTo("[c-1]");
        assertThat(message.legacyFields()).containsEntry("http.direction", "out");
    }

    @Test
    void upstreamTimeoutIsLoggedWithErrorType() {
        MockServerWebExchange exchange = routed("/api/cards/pay", "http://cards.svc:8080/v1/pay", "/api/cards/**");
        GatewayFilterChain chain = ex -> Mono.error(new java.util.concurrent.TimeoutException("response timeout"));

        assertThatThrownBy(() -> filter().filter(exchange, chain).block())
            .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);

        HttpLogMessage message = sink.single(Level.ERROR);
        assertThat(message.get("error.type")).isEqualTo(java.util.concurrent.TimeoutException.class.getName());
        assertThat(message.getFormattedMessage()).contains("FAILED (TimeoutException)");
    }

    @Test
    void requestThatWasNotRoutedProducesNoUpstreamRecord() {
        // запрос отклонён фильтром gateway до выбора адреса: исходящего вызова не было
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/cards/pay"));

        filter().filter(exchange, ex -> Mono.empty()).block();

        assertThat(sink.events).isEmpty();
    }

    @Test
    void excludedUpstreamPathsAreNotLogged() {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setExcludePaths(List.of("/internal/token/**"));
        MockServerWebExchange exchange =
            routed("/api/token/check", "http://auth.svc/internal/token/check", "/api/token/**");

        new GatewayUpstreamLoggingFilter(new HttpLogSettings(properties), sink)
            .filter(exchange, ex -> Mono.empty()).block();

        assertThat(sink.events).isEmpty();
    }

    @Test
    void correlationHeadersAreAddedToProxiedRequest() {
        MockServerWebExchange exchange = routed("/api/cards/pay", "http://cards.svc:8080/v1/pay", "/api/cards/**");
        exchange.getAttributes().put(Correlation.USER_GUID, "u-1");

        HttpHeaders upstream = new GatewayCorrelationHeadersFilter(List.of())
            .filter(exchange.getRequest().getHeaders(), exchange);

        assertThat(upstream.getFirst(Correlation.CORRELATION_ID)).isEqualTo("c-1");
        assertThat(upstream.getFirst(Correlation.CLIENT_DEVICE_ID)).isEqualTo("cd-1");
        assertThat(upstream.getFirst(Correlation.USER_GUID_HEADER)).isEqualTo("u-1");
        // фильтр работает только с исходящим запросом
        assertThat(new GatewayCorrelationHeadersFilter(List.of()).supports(HttpHeadersFilter.Type.RESPONSE)).isFalse();
    }

    @Test
    void headerSetByServiceIsNotOverwritten() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/cards")
            .header(Correlation.CORRELATION_ID, "own"));
        exchange.getAttributes().put(Correlation.CORRELATION_ID, "c-1");

        HttpHeaders upstream = new GatewayCorrelationHeadersFilter(List.of())
            .filter(exchange.getRequest().getHeaders(), exchange);

        assertThat(upstream.getFirst(Correlation.CORRELATION_ID)).isEqualTo("own");
    }

    @Test
    void userContextDoesNotLeakToForeignUpstreamHost() {
        MockServerWebExchange exchange = routed("/api/wu/send", "https://api.westernunion.com/send", "/api/wu/**");
        exchange.getAttributes().put(Correlation.USER_GUID, "u-1");

        HttpHeaders upstream = new GatewayCorrelationHeadersFilter(List.of("*.svc.cluster.local"))
            .filter(exchange.getRequest().getHeaders(), exchange);

        assertThat(upstream.getFirst(Correlation.USER_GUID_HEADER)).isNull();
        assertThat(upstream.getFirst(Correlation.CORRELATION_ID)).isEqualTo("c-1");
    }

    @Test
    void routeIsTakenFromMatchedPathAndFallsBackToRouteId() {
        MockServerWebExchange withPath = routed("/api/cards", "http://cards.svc/v1", "/api/cards/**");
        assertThat(GatewayRoutes.of(withPath)).isEqualTo("/api/cards/**");
        assertThat(GatewayRoutes.routeId(withPath)).isEqualTo("cards-service");

        MockServerWebExchange withoutPath = routed("/api/cards", "http://cards.svc/v1", "/api/cards/**");
        withoutPath.getAttributes().remove(ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR);
        assertThat(GatewayRoutes.of(withoutPath)).isEqualTo("cards-service");
    }
}
