package uz.b2c.kapitalbank.commons.observability.reactive;

import io.micrometer.context.ContextRegistry;
import org.apache.logging.log4j.LogManager;
import org.springframework.beans.factory.InitializingBean;
import reactor.core.publisher.Hooks;

/**
 * Включает перенос идентификаторов корреляции между потоками реактивной цепочки: регистрирует
 * {@link CorrelationThreadLocalAccessor} и автоматическое распространение контекста Reactor. Без этого
 * {@code log.info(...)} в коде реактивного сервиса пишется без correlationId, потому что обработка одного
 * запроса идёт на разных потоках, а MDC привязан к потоку.
 * <p>
 * Настройка глобальная для приложения, поэтому её можно выключить:
 * {@code lib.observability.correlation.reactive-context-propagation=false}.
 */
public final class CorrelationContextPropagation implements InitializingBean {

    @Override
    public void afterPropertiesSet() {
        try {
            // повторная регистрация (например, второй контекст в тестах) не должна дублировать аксессор
            ContextRegistry registry = ContextRegistry.getInstance();
            registry.removeThreadLocalAccessor(ReactiveCorrelation.CONTEXT_KEY);
            registry.registerThreadLocalAccessor(new CorrelationThreadLocalAccessor());
            Hooks.enableAutomaticContextPropagation();
        } catch (LinkageError | RuntimeException e) {
            // старая версия reactor-core или context-propagation: корреляция в атрибутах обмена и в записях
            // библиотеки продолжает работать, в логах сервиса correlationId может отсутствовать
            LogManager.getLogger("lib.observability")
                .warn("lib-observability: перенос correlationId между реактивными потоками не включён", e);
        }
    }
}
