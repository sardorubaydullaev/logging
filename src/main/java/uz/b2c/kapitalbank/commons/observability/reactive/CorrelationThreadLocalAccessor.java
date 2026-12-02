package uz.b2c.kapitalbank.commons.observability.reactive;

import io.micrometer.context.ThreadLocalAccessor;
import org.apache.logging.log4j.ThreadContext;

import java.util.Map;

/**
 * Возвращает идентификаторы корреляции в MDC на каждом потоке, где продолжается реактивная цепочка. Благодаря
 * этому {@code log.info(...)} в коде сервиса пишется с correlationId, хотя обработка запроса переходит с потока
 * на поток. Регистрируется в {@code ContextRegistry} вместе с {@code Hooks.enableAutomaticContextPropagation()}.
 */
public final class CorrelationThreadLocalAccessor implements ThreadLocalAccessor<Map<String, String>> {

    @Override
    public Object key() {
        return ReactiveCorrelation.CONTEXT_KEY;
    }

    @Override
    public Map<String, String> getValue() {
        Map<String, String> ids = ReactiveCorrelation.fromMdc();
        return ids.isEmpty() ? null : ids;
    }

    @Override
    public void setValue(final Map<String, String> value) {
        for (String key : ReactiveCorrelation.KEYS) {
            String id = value.get(key);
            if (id != null) {
                ThreadContext.put(key, id);
            } else {
                ThreadContext.remove(key);
            }
        }
    }

    /** Вне реактивной цепочки идентификаторов быть не должно: иначе они попадут в чужую запись лога. */
    @Override
    public void setValue() {
        ReactiveCorrelation.KEYS.forEach(ThreadContext::remove);
    }

    @Override
    public void restore(final Map<String, String> previousValue) {
        setValue(previousValue);
    }

    @Override
    public void restore() {
        setValue();
    }
}
