package uz.b2c.kapitalbank.commons.observability;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationExchangeFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationWebFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.ReactiveCorrelation;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Корреляция реактивного обмена: атрибуты обмена (их читает код сервиса), Reactor Context (из него берут
 * исходящие вызовы) и заголовки ответа — те же имена, что у сервлетного CorrelationFilter.
 */
class ReactiveCorrelationTest {

    private final CorrelationWebFilter filter = new CorrelationWebFilter(0);

    @Test
    void incomingIdsGoToAttributesContextAndResponseHeaders() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header(Correlation.CORRELATION_ID, "c-1")
            .header(Correlation.USER_GUID_HEADER, "u-1")
            .header(Correlation.DEVICE_ID_HEADER, "d-1"));
        AtomicReference<Map<String, String>> inContext = new AtomicReference<>();
        WebFilterChain chain = ignored -> Mono.deferContextual(context -> {
            inContext.set(ReactiveCorrelation.ids(context));
            return Mono.empty();
        });

        filter.filter(exchange, chain).block();

        assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isEqualTo("c-1");
        // устройство прислано в DeviceId: оно и становится clientDeviceId, как в прежней реактивной библиотеке,
        // и при этом остаётся отдельным полем deviceId
        assertThat(exchange.<String>getAttribute(Correlation.CLIENT_DEVICE_ID)).isEqualTo("d-1");
        assertThat(exchange.getResponse().getHeaders().getFirst(Correlation.CORRELATION_ID)).isEqualTo("c-1");
        assertThat(exchange.getResponse().getHeaders().getFirst(Correlation.CLIENT_DEVICE_ID)).isEqualTo("d-1");
        assertThat(inContext.get())
            .containsEntry(Correlation.CORRELATION_ID, "c-1")
            .containsEntry(Correlation.USER_GUID, "u-1")
            .containsEntry(Correlation.DEVICE_ID, "d-1");
    }

    /**
     * Gateway — край периметра: мобильное приложение присылает идентификатор запроса в X-Request-Id, а не в
     * correlationId. Так читала прежняя реактивная библиотека, и сквозная корреляция от приложения сохраняется.
     */
    @Test
    void requestIdHeaderFromMobileAppBecomesCorrelationId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header(CorrelationHeaders.REQUEST_ID_HEADER, "r-1")
            .header(Correlation.DEVICE_ID_HEADER, "d-9"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isEqualTo("r-1");
        // устройство из DeviceId, как в прежней реактивной библиотеке
        assertThat(exchange.<String>getAttribute(Correlation.CLIENT_DEVICE_ID)).isEqualTo("d-9");
    }

    @Test
    void correlationIdFromAnotherServiceWinsOverRequestId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header(Correlation.CORRELATION_ID, "c-1")
            .header(CorrelationHeaders.REQUEST_ID_HEADER, "r-1"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        // сервис за gateway: correlationId уже проставлен вызывающим, он и идёт дальше
        assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isEqualTo("c-1");
    }

    @Test
    void headerNamesAreConfigurable() {
        CorrelationWebFilter custom = new CorrelationWebFilter(
            new CorrelationHeaders(List.of("X-Trace-Info"), List.of("X-Device-Info")), 0);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header("X-Trace-Info", "t-1")
            .header("X-Device-Info", "dev-1")
            .header(Correlation.CORRELATION_ID, "ignored"));

        custom.filter(exchange, ignored -> Mono.empty()).block();

        assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isEqualTo("t-1");
        assertThat(exchange.<String>getAttribute(Correlation.CLIENT_DEVICE_ID)).isEqualTo("dev-1");
    }

    @Test
    void withoutDeviceHeadersClientDeviceIdEqualsCorrelationId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header(Correlation.CORRELATION_ID, "c-1"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertThat(exchange.<String>getAttribute(Correlation.CLIENT_DEVICE_ID)).isEqualTo("c-1");
    }

    @Test
    void clientDeviceIdHeaderWinsOverDeviceIdHeader() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header(Correlation.CORRELATION_ID, "c-1")
            .header(Correlation.CLIENT_DEVICE_ID, "cd-1")
            .header(Correlation.DEVICE_ID_HEADER, "d-1"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        // сервис за gateway: clientDeviceId уже проставлен, его и передаём дальше
        assertThat(exchange.<String>getAttribute(Correlation.CLIENT_DEVICE_ID)).isEqualTo("cd-1");
        assertThat(exchange.<String>getAttribute(Correlation.DEVICE_ID)).isEqualTo("d-1");
    }

    @Test
    void missingCorrelationIdIsGeneratedAndControlCharactersAreRemoved() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/api/v1/cards")
            .header(Correlation.CLIENT_DEVICE_ID, "dev\r\nfake=1"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isNotBlank();
        // через заголовок нельзя вписать в лог поддельную строку
        assertThat(exchange.<String>getAttribute(Correlation.CLIENT_DEVICE_ID)).isEqualTo("devfake=1");
    }

    @Test
    void outgoingWebClientCallCarriesIdsFromReactorContext() {
        Map<String, String> ids = Map.of(
            Correlation.CORRELATION_ID, "c-1",
            Correlation.CLIENT_DEVICE_ID, "cd-1",
            Correlation.USER_GUID, "u-1");
        AtomicReference<ClientRequest> sent = new AtomicReference<>();

        new CorrelationExchangeFilter(List.of("*.svc.cluster.local"))
            .filter(ClientRequest
                    .create(HttpMethod.GET, URI.create("http://cards.svc.cluster.local/v1/cards")).build(),
                request -> {
                    sent.set(request);
                    return Mono.just(ClientResponse
                        .create(HttpStatus.OK).build());
                })
            .contextWrite(context -> ReactiveCorrelation.write(context, ids))
            .block();

        assertThat(sent.get().headers().getFirst(Correlation.CORRELATION_ID)).isEqualTo("c-1");
        assertThat(sent.get().headers().getFirst(Correlation.CLIENT_DEVICE_ID)).isEqualTo("cd-1");
        assertThat(sent.get().headers().getFirst(Correlation.USER_GUID_HEADER)).isEqualTo("u-1");
    }

    @Test
    void userContextDoesNotLeakToForeignHosts() {
        AtomicReference<ClientRequest> sent = new AtomicReference<>();

        new CorrelationExchangeFilter(List.of("*.svc.cluster.local"))
            .filter(ClientRequest
                    .create(HttpMethod.GET, URI.create("https://evil.example.com/v1")).build(),
                request -> {
                    sent.set(request);
                    return Mono.just(ClientResponse
                        .create(HttpStatus.OK).build());
                })
            .contextWrite(context -> ReactiveCorrelation.write(context,
                Map.of(Correlation.CORRELATION_ID, "c-1", Correlation.USER_GUID, "u-1")))
            .block();

        assertThat(sent.get().headers().getFirst(Correlation.USER_GUID_HEADER)).isNull();
        // correlationId передаётся всегда
        assertThat(sent.get().headers().getFirst(Correlation.CORRELATION_ID)).isEqualTo("c-1");
    }

    @Test
    void outsideOfRequestCorrelationIdIsGenerated() {
        AtomicReference<ClientRequest> sent = new AtomicReference<>();

        new CorrelationExchangeFilter()
            .filter(ClientRequest
                    .create(HttpMethod.GET, URI.create("http://cards/v1")).build(),
                request -> {
                    sent.set(request);
                    return Mono.just(ClientResponse
                        .create(HttpStatus.OK).build());
                })
            .block();

        assertThat(sent.get().headers().getFirst(Correlation.CORRELATION_ID)).isNotBlank();
    }
}
