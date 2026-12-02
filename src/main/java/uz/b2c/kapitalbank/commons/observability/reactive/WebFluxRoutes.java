package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ServerWebExchange;

/**
 * {@code http.route} обычного реактивного сервиса — шаблон пути обработчика, который выбрал WebFlux
 * ({@code /api/v1/cards/{id}}). У gateway маршрут свой, его подставляет {@code GatewayRoutes}.
 */
public final class WebFluxRoutes {

    private WebFluxRoutes() {
    }

    public static String of(final ServerWebExchange exchange) {
        Object pattern = exchange.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? null : pattern.toString();
    }
}
