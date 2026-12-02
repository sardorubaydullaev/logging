package uz.b2c.kapitalbank.commons.observability.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.Correlation;
import uz.b2c.kapitalbank.commons.observability.CorrelationHeaders;
import uz.b2c.kapitalbank.commons.observability.HttpLogSettings;
import uz.b2c.kapitalbank.commons.observability.MaskingRules;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayCorrelationHeadersFilter;
import uz.b2c.kapitalbank.commons.observability.gateway.GatewayUpstreamLoggingFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationExchangeFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.CorrelationWebFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpClientLoggingExchangeFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpRouteResolver;
import uz.b2c.kapitalbank.commons.observability.reactive.HttpServerLoggingWebFilter;
import uz.b2c.kapitalbank.commons.observability.reactive.WebClientLoggingInstaller;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Реактивные сервисы (WebFlux, Spring Cloud Gateway) получают свои фильтры, сервлетные — свои,
 * и один тип приложения никогда не получает бины другого.
 */
class ReactiveObservabilityAutoConfigurationTest {

    private final ReactiveWebApplicationContextRunner reactive = new ReactiveWebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class,
            ReactiveObservabilityAutoConfiguration.class, GatewayObservabilityAutoConfiguration.class));

    private final WebApplicationContextRunner servlet = new WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class,
            ReactiveObservabilityAutoConfiguration.class, GatewayObservabilityAutoConfiguration.class));

    @Test
    void reactiveApplicationGetsWebFiltersAndWebClientFilters() {
        reactive.run(context -> {
            assertThat(context).hasSingleBean(CorrelationWebFilter.class);
            assertThat(context).hasSingleBean(HttpServerLoggingWebFilter.class);
            assertThat(context).hasSingleBean(CorrelationExchangeFilter.class);
            assertThat(context).hasSingleBean(HttpClientLoggingExchangeFilter.class);
            assertThat(context).hasSingleBean(WebClientLoggingInstaller.class);
            assertThat(context).hasSingleBean(HttpLogSettings.class);
            // маскирование общее с сервлетной конфигурацией
            assertThat(context).hasSingleBean(MaskingRules.class);
            // сервлетные бины реактивному приложению не достаются
            assertThat(context).doesNotHaveBean("libObservabilityCorrelationFilter");
            assertThat(context).doesNotHaveBean("libObservabilityHttpServerLoggingFilter");
        });
    }

    @Test
    void servletApplicationDoesNotGetReactiveBeans() {
        servlet.run(context -> {
            assertThat(context).hasBean("libObservabilityCorrelationFilter");
            assertThat(context).doesNotHaveBean(CorrelationWebFilter.class);
            assertThat(context).doesNotHaveBean(HttpServerLoggingWebFilter.class);
            assertThat(context).doesNotHaveBean(GatewayUpstreamLoggingFilter.class);
        });
    }

    @Test
    void masterSwitchOffRemovesEverythingReactive() {
        reactive.withPropertyValues("lib.observability.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(CorrelationWebFilter.class);
            assertThat(context).doesNotHaveBean(HttpServerLoggingWebFilter.class);
            assertThat(context).doesNotHaveBean(GatewayUpstreamLoggingFilter.class);
            assertThat(context).doesNotHaveBean(GatewayCorrelationHeadersFilter.class);
        });
    }

    @Test
    void httpLogSwitchOffKeepsCorrelationOnly() {
        reactive.withPropertyValues("lib.observability.http-log.enabled=false").run(context -> {
            assertThat(context).hasSingleBean(CorrelationWebFilter.class);
            assertThat(context).hasSingleBean(GatewayCorrelationHeadersFilter.class);
            assertThat(context).doesNotHaveBean(HttpServerLoggingWebFilter.class);
            assertThat(context).doesNotHaveBean(GatewayUpstreamLoggingFilter.class);
        });
    }

    @Test
    void correlationSwitchOffKeepsHttpLogOnly() {
        reactive.withPropertyValues("lib.observability.correlation.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(CorrelationWebFilter.class);
            assertThat(context).doesNotHaveBean(GatewayCorrelationHeadersFilter.class);
            assertThat(context).hasSingleBean(HttpServerLoggingWebFilter.class);
            assertThat(context).hasSingleBean(GatewayUpstreamLoggingFilter.class);
        });
    }

    /** На classpath с gateway http.route берётся из маршрута gateway, а не из шаблона обработчика WebFlux. */
    @Test
    void gatewayRouteResolverIsUsedWhenGatewayIsOnClasspath() {
        reactive.run(context -> {
            assertThat(context).hasSingleBean(HttpRouteResolver.class);
            assertThat(context).hasSingleBean(GatewayUpstreamLoggingFilter.class);
            assertThat(context).hasSingleBean(GatewayCorrelationHeadersFilter.class);

            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/cards"));
            exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR, "/api/cards/**");
            assertThat(context.getBean(HttpRouteResolver.class).apply(exchange)).isEqualTo("/api/cards/**");
        });
    }

    /** Край периметра: по умолчанию работает и X-Request-Id от мобильного приложения. */
    @Test
    void requestIdHeaderWorksOutOfTheBox() {
        reactive.run(context -> {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/cards")
                .header(CorrelationHeaders.REQUEST_ID_HEADER, "r-1"));

            context.getBean(CorrelationWebFilter.class).filter(exchange, ignored -> Mono.empty()).block();

            assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isEqualTo("r-1");
        });
    }

    @Test
    void idHeadersComeFromProperties() {
        reactive.withPropertyValues("lib.observability.correlation.id-headers=X-Trace-Info").run(context -> {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/cards")
                .header("X-Trace-Info", "t-1")
                .header(CorrelationHeaders.REQUEST_ID_HEADER, "r-1"));

            context.getBean(CorrelationWebFilter.class).filter(exchange, ignored -> Mono.empty()).block();

            assertThat(exchange.<String>getAttribute(Correlation.CORRELATION_ID)).isEqualTo("t-1");
        });
    }

    @Test
    void correlationFilterRunsBeforeLoggingFilter() {
        reactive.run(context -> {
            WebFilter correlation = context.getBean(CorrelationWebFilter.class);
            WebFilter logging = context.getBean(HttpServerLoggingWebFilter.class);
            assertThat(((org.springframework.core.Ordered) correlation).getOrder())
                .isLessThan(((org.springframework.core.Ordered) logging).getOrder());
        });
    }
}
