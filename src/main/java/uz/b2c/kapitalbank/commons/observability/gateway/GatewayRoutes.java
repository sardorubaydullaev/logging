package uz.b2c.kapitalbank.commons.observability.gateway;

import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.web.server.ServerWebExchange;

import java.net.URI;

/**
 * Маршрут Spring Cloud Gateway из атрибутов обмена. Атрибуты ставит сам gateway: маршрут — обработчик предикатов,
 * адрес внешней системы — {@code RouteToRequestUrlFilter}, поэтому к моменту записи в лог они уже есть.
 */
public final class GatewayRoutes {

    private GatewayRoutes() {
    }

    /**
     * {@code http.route}: шаблон пути, по которому сработал предикат маршрута ({@code /api/v1/cards/**}), — он
     * ближе всего к смыслу {@code http.route} в OpenTelemetry. Если шаблона нет (маршрут задан не по пути),
     * в поле идёт идентификатор маршрута.
     */
    public static String of(final ServerWebExchange exchange) {
        Object matched = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR);
        if (matched != null) {
            return matched.toString();
        }
        return routeId(exchange);
    }

    /** Идентификатор маршрута из конфигурации сервиса ({@code routes.<id>}). */
    public static String routeId(final ServerWebExchange exchange) {
        Object route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route instanceof Route known ? known.getId() : null;
    }

    /** Адрес внешней системы, в которую gateway проксирует запрос. */
    public static URI upstream(final ServerWebExchange exchange) {
        Object url = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR);
        return url instanceof URI uri ? uri : null;
    }
}
