package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.Correlation;
import uz.b2c.kapitalbank.commons.observability.CorrelationHeaders;

import java.util.Map;

/**
 * Реактивный аналог сервлетного {@code CorrelationFilter}: кладёт идентификаторы входящего запроса в атрибуты
 * обмена, в Reactor Context и в заголовки ответа. Имена заголовков и ключей те же, поэтому сервисы на сервлетах
 * и на WebFlux (gateway) передают корреляцию друг другу без потерь.
 * <p>
 * Откуда берутся идентификаторы — в {@link CorrelationHeaders}: у gateway это {@code X-Request-Id} и
 * {@code DeviceId} от мобильного приложения, как в прежней реактивной библиотеке, у сервиса за gateway —
 * {@code correlationId} и {@code clientDeviceId}.
 */
public class CorrelationWebFilter implements WebFilter, Ordered {

    private final CorrelationHeaders names;
    private final int order;

    public CorrelationWebFilter(final int order) {
        this(CorrelationHeaders.defaults(), order);
    }

    public CorrelationWebFilter(final CorrelationHeaders names, final int order) {
        this.names = names;
        this.order = order;
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        Map<String, String> ids = ReactiveCorrelation.of(exchange.getRequest(), names);
        // заголовки ставятся до обработки: после коммита ответа добавить их уже нельзя
        HttpHeaders responseHeaders = exchange.getResponse().getHeaders();
        responseHeaders.set(Correlation.CORRELATION_ID, ids.get(Correlation.CORRELATION_ID));
        responseHeaders.set(Correlation.CLIENT_DEVICE_ID, ids.get(Correlation.CLIENT_DEVICE_ID));
        ReactiveCorrelation.toAttributes(exchange, ids);
        return chain.filter(exchange).contextWrite(context -> ReactiveCorrelation.write(context, ids));
    }
}
