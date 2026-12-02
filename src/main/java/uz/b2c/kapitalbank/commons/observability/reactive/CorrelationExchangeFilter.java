package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.Correlation;
import uz.b2c.kapitalbank.commons.observability.HostMatcher;

import java.util.List;
import java.util.Map;

/**
 * Передаёт идентификаторы корреляции в исходящие вызовы WebClient: correlationId и clientDeviceId, как прежний
 * {@code TraceInfoWebClientInterceptor} реактивной библиотеки, и userGuid/deviceId, как раньше делал baggage
 * трассировки. Идентификаторы берутся из Reactor Context (MDC на реактивных потоках не сохраняется), а вне
 * входящего запроса — из MDC или генерируются.
 */
public class CorrelationExchangeFilter implements ExchangeFilterFunction, Ordered {

    private final List<String> userContextHosts;

    public CorrelationExchangeFilter() {
        this(List.of());
    }

    /**
     * @param userContextHosts хосты, которым передаются UserGuid и DeviceId; пусто — всем
     */
    public CorrelationExchangeFilter(final List<String> userContextHosts) {
        this.userContextHosts = HostMatcher.normalize(userContextHosts);
    }

    @Override
    public int getOrder() {
        // раньше логирующего фильтра, чтобы заголовки корреляции попали в лог исходящего вызова
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<ClientResponse> filter(final ClientRequest request, final ExchangeFunction next) {
        return Mono.deferContextual(context -> {
            Map<String, String> ids = ReactiveCorrelation.ids(context);
            ClientRequest withCorrelation = ClientRequest.from(request)
                .headers(headers -> apply(headers, ids, request.url().getHost()))
                .build();
            return next.exchange(withCorrelation);
        });
    }

    private void apply(final HttpHeaders headers, final Map<String, String> ids, final String host) {
        String correlationId = ids.get(Correlation.CORRELATION_ID);
        if (correlationId == null) {
            correlationId = Correlation.newId();
        }
        String clientDeviceId = ids.get(Correlation.CLIENT_DEVICE_ID);
        // заголовки, которые сервис поставил сам (например, вызов от имени другого клиента), не перезаписываются
        setIfAbsent(headers, Correlation.CORRELATION_ID, correlationId);
        setIfAbsent(headers, Correlation.CLIENT_DEVICE_ID, clientDeviceId != null ? clientDeviceId : correlationId);
        if (HostMatcher.allowed(userContextHosts, host)) {
            setIfPresent(headers, Correlation.USER_GUID_HEADER, ids.get(Correlation.USER_GUID));
            setIfPresent(headers, Correlation.DEVICE_ID_HEADER, ids.get(Correlation.DEVICE_ID));
        }
    }

    private static void setIfPresent(final HttpHeaders headers, final String name, final String value) {
        if (value != null) {
            setIfAbsent(headers, name, value);
        }
    }

    private static void setIfAbsent(final HttpHeaders headers, final String name, final String value) {
        if (!headers.containsKey(name)) {
            headers.set(name, value);
        }
    }
}
