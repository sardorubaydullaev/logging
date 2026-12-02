package uz.b2c.kapitalbank.commons.observability.gateway;

import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;
import uz.b2c.kapitalbank.commons.observability.Correlation;
import uz.b2c.kapitalbank.commons.observability.HostMatcher;
import uz.b2c.kapitalbank.commons.observability.UriTarget;
import uz.b2c.kapitalbank.commons.observability.reactive.ReactiveCorrelation;

import java.net.URI;
import java.util.List;
import java.util.Map;

/**
 * Передаёт идентификаторы корреляции в проксируемый запрос. Проксирование gateway идёт мимо WebClient и
 * RestTemplate — заголовки исходящего запроса собирает сам gateway через {@link HttpHeadersFilter}, поэтому
 * корреляция до внешней системы доходит только так.
 * <p>
 * Идентификаторы берутся из атрибутов обмена, которые поставил {@code CorrelationWebFilter}. Заголовки, которые
 * сервис выставил сам, не перезаписываются.
 */
public class GatewayCorrelationHeadersFilter implements HttpHeadersFilter, Ordered {

    private final List<String> userContextHosts;

    public GatewayCorrelationHeadersFilter(final List<String> userContextHosts) {
        this.userContextHosts = HostMatcher.normalize(userContextHosts);
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public boolean supports(final Type type) {
        return Type.REQUEST == type;
    }

    @Override
    public HttpHeaders filter(final HttpHeaders input, final ServerWebExchange exchange) {
        Map<String, String> ids = ReactiveCorrelation.ids(exchange);
        if (ids.isEmpty()) {
            return input;
        }
        HttpHeaders result = new HttpHeaders();
        result.addAll(input);
        setIfAbsent(result, Correlation.CORRELATION_ID, ids.get(Correlation.CORRELATION_ID));
        setIfAbsent(result, Correlation.CLIENT_DEVICE_ID, ids.get(Correlation.CLIENT_DEVICE_ID));
        URI upstream = GatewayRoutes.upstream(exchange);
        if (HostMatcher.allowed(userContextHosts, upstream == null ? null : UriTarget.host(upstream))) {
            setIfAbsent(result, Correlation.USER_GUID_HEADER, ids.get(Correlation.USER_GUID));
            setIfAbsent(result, Correlation.DEVICE_ID_HEADER, ids.get(Correlation.DEVICE_ID));
        }
        return result;
    }

    private static void setIfAbsent(final HttpHeaders headers, final String name, final String value) {
        if (value != null && !headers.containsKey(name)) {
            headers.set(name, value);
        }
    }
}
