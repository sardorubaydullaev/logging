package uz.b2c.kapitalbank.commons.observability.autoconfigure;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import uz.b2c.kapitalbank.commons.observability.HttpLogSettings;
import uz.b2c.kapitalbank.commons.observability.ObservabilityProperties;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationContextPropagation;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationExchangeFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationWebFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpClientLoggingExchangeFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpRouteResolver;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpServerLoggingWebFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.WebClientLoggingInstaller;
import uz.b2c.kapitalbank.commons.observability.reactive.WebFluxRoutes;

/**
 * То же, что {@link ObservabilityAutoConfiguration} делает для сервлетных сервисов, — для реактивных
 * (WebFlux, Spring Cloud Gateway): корреляция запросов и одна запись в лог на HTTP-обмен. Переключатели,
 * свойства, имена полей и уровни записей общие, поэтому логи сервлетных и реактивных сервисов читаются одинаково.
 * <p>
 * Бины маскирования ({@code MaskingRules}) общие и приходят из {@link ObservabilityAutoConfiguration}.
 */
@AutoConfiguration(after = ObservabilityAutoConfiguration.class)
@ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnClass(name = "org.springframework.web.server.WebFilter")
@EnableConfigurationProperties(ObservabilityProperties.class)
public class ReactiveObservabilityAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".correlation.enabled", havingValue = "true", matchIfMissing = true)
    static class CorrelationConfiguration {

        @Bean
        @ConditionalOnMissingBean
        CorrelationWebFilter libObservabilityCorrelationWebFilter(final ObservabilityProperties properties) {
            return new CorrelationWebFilter(properties.getCorrelation().headers(),
                ObservabilityAutoConfiguration.CORRELATION_FILTER_ORDER);
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnClass(name = "org.springframework.web.reactive.function.client.WebClient")
        CorrelationExchangeFilter libObservabilityCorrelationExchangeFilter(final ObservabilityProperties properties) {
            return new CorrelationExchangeFilter(properties.getCorrelation().getUserContextHosts());
        }

        /**
         * Перенос correlationId между потоками реактивной цепочки: нужен, чтобы записи самого сервиса
         * (не библиотеки) тоже писались с correlationId.
         */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnClass(name = "io.micrometer.context.ContextRegistry")
        @ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".correlation.reactive-context-propagation",
            havingValue = "true", matchIfMissing = true)
        CorrelationContextPropagation libObservabilityCorrelationContextPropagation() {
            return new CorrelationContextPropagation();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = ObservabilityProperties.PREFIX + ".http-log.enabled", havingValue = "true", matchIfMissing = true)
    @ConditionalOnClass(name = "com.fasterxml.jackson.core.JsonFactory")
    static class HttpLogConfiguration {

        @Bean
        @ConditionalOnMissingBean
        HttpLogSettings libObservabilityHttpLogSettings(final ObservabilityProperties properties) {
            return new HttpLogSettings(properties.getHttpLog());
        }

        /**
         * {@code http.route} берётся у gateway из его маршрутов, а у обычного сервиса — из шаблона пути
         * обработчика WebFlux.
         */
        @Bean
        @ConditionalOnMissingBean
        HttpServerLoggingWebFilter libObservabilityHttpServerLoggingWebFilter(
            final HttpLogSettings settings, final ObjectProvider<HttpRouteResolver> routes) {
            HttpRouteResolver resolver = routes.getIfAvailable(() -> WebFluxRoutes::of);
            return new HttpServerLoggingWebFilter(settings, resolver,
                ObservabilityAutoConfiguration.LOGGING_FILTER_ORDER);
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnClass(name = "org.springframework.web.reactive.function.client.WebClient")
        HttpClientLoggingExchangeFilter libObservabilityHttpClientLoggingExchangeFilter(final HttpLogSettings settings) {
            return new HttpClientLoggingExchangeFilter(settings);
        }

        /**
         * Подключение фильтров ко всем бинам {@code WebClient.Builder} сервиса. Пост-процессор статический и
         * берёт фильтры лениво, чтобы не тянуть зависимости раньше времени.
         */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnClass(name = "org.springframework.web.reactive.function.client.WebClient")
        static WebClientLoggingInstaller libObservabilityWebClientInstaller(
            final ObjectProvider<CorrelationExchangeFilter> correlation,
            final ObjectProvider<HttpClientLoggingExchangeFilter> logging) {
            return new WebClientLoggingInstaller(correlation::getIfAvailable, logging::getIfAvailable);
        }
    }
}
