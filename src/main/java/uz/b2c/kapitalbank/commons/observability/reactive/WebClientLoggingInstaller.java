package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.function.Supplier;

/**
 * Добавляет фильтры корреляции и логирования во все бины {@code WebClient.Builder} контекста — так же, как
 * {@code RestTemplateLoggingInstaller} делает это для RestTemplate, чтобы замена библиотеки не требовала правок
 * в сервисе. Клиент, собранный через {@code WebClient.builder()} внутри метода (минуя бин builder'а),
 * инструментируется только явным {@code .filter(...)}: сам builder библиотеке не виден.
 * <p>
 * Повторно фильтры не добавляются; порядок задают сами фильтры через Ordered: сначала заголовки корреляции,
 * последним — логирование.
 */
public final class WebClientLoggingInstaller implements BeanPostProcessor {

    private final Supplier<CorrelationExchangeFilter> correlation;
    private final Supplier<HttpClientLoggingExchangeFilter> logging;

    /** Фильтры берутся лениво: пост-процессор создаётся раньше остальных бинов. */
    public WebClientLoggingInstaller(final Supplier<CorrelationExchangeFilter> correlation,
                                     final Supplier<HttpClientLoggingExchangeFilter> logging) {
        this.correlation = correlation;
        this.logging = logging;
    }

    @Override
    public Object postProcessAfterInitialization(final Object bean, final String beanName) {
        if (bean instanceof WebClient.Builder builder) {
            customize(builder);
        }
        return bean;
    }

    public void customize(final WebClient.Builder builder) {
        CorrelationExchangeFilter correlationFilter = this.correlation.get();
        HttpClientLoggingExchangeFilter loggingFilter = this.logging.get();
        builder.filters(filters -> {
            if (correlationFilter != null && filters.stream().noneMatch(CorrelationExchangeFilter.class::isInstance)) {
                filters.add(correlationFilter);
            }
            if (loggingFilter != null && filters.stream().noneMatch(HttpClientLoggingExchangeFilter.class::isInstance)) {
                filters.add(loggingFilter);
            }
        });
    }
}
