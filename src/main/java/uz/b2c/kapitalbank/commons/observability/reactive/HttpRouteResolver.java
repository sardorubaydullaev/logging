package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.web.server.ServerWebExchange;

import java.util.function.Function;

/**
 * Откуда брать {@code http.route} для записи о входящем запросе. У обычного реактивного сервиса это шаблон пути
 * обработчика WebFlux ({@link WebFluxRoutes}), у Spring Cloud Gateway — маршрут gateway. Сервис может задать
 * свой бин и писать в поле что-то своё.
 */
@FunctionalInterface
public interface HttpRouteResolver extends Function<ServerWebExchange, String> {
}
