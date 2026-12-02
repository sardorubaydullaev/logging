package uz.b2c.kapitalbank.commons.observability.autoconfigure;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import uz.b2c.kapitalbank.commons.observability.HttpLogSettings;
import uz.b2c.kapitalbank.commons.observability.ObservabilityProperties;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayCorrelationHeadersFilter;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayRoutes;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayUpstreamLoggingFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpRouteResolver;

/**
 * Часть библиотеки, которая нужна только Spring Cloud Gateway. Проксирование gateway идёт мимо WebClient и
 * RestTemplate: его выполняет {@code NettyRoutingFilter}, поэтому и запись об исходящем вызове, и передачу
 * заголовков корреляции во внешнюю систему делают фильтры gateway, а не интерцепторы клиента.
 * <p>
 * Подключается, только если в сервисе есть Spring Cloud Gateway; обычным реактивным сервисам ничего не добавляет.
 */
@AutoConfiguration(after = ReactiveObservabilityAutoConfiguration.class)
@ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnClass(name = "org.springframework.cloud.gateway.filter.GlobalFilter")
@EnableConfigurationProperties(ObservabilityProperties.class)
public class GatewayObservabilityAutoConfiguration {

    /** {@code http.route} входящего запроса для gateway — его маршрут, а не шаблон обработчика WebFlux. */
    @Bean
    @ConditionalOnMissingBean
    HttpRouteResolver libObservabilityGatewayRouteResolver() {
        return GatewayRoutes::of;
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(HttpLogSettings.class)
    @ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".http-log.enabled", havingValue = "true", matchIfMissing = true)
    GatewayUpstreamLoggingFilter libObservabilityGatewayUpstreamLoggingFilter(final HttpLogSettings settings) {
        return new GatewayUpstreamLoggingFilter(settings);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".correlation.enabled", havingValue = "true", matchIfMissing = true)
    GatewayCorrelationHeadersFilter libObservabilityGatewayCorrelationHeaders(final ObservabilityProperties properties) {
        return new GatewayCorrelationHeadersFilter(properties.getCorrelation().getUserContextHosts());
    }
}
