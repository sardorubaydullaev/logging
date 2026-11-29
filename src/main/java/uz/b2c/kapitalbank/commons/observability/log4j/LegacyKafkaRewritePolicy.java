package uz.b2c.kapitalbank.commons.observability.log4j;

import org.apache.logging.log4j.core.Core;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.rewrite.RewritePolicy;
import org.apache.logging.log4j.core.config.plugins.Plugin;
import org.apache.logging.log4j.core.config.plugins.PluginAttribute;
import org.apache.logging.log4j.core.config.plugins.PluginFactory;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import uz.b2c.kapitalbank.commons.observability.HttpLogMessage;

/**
 * Перед очередью Kafka-топика заменяет HTTP-запись лёгкой копией с прежним набором полей ({@link
 * HttpLogMessage#legacyCopy}). Без этого очередь на время недоступности Kafka держит полные записи с телами
 * до 64 КБ, хотя в топик уходит не больше 5000 символов на строку. Остальные события не меняются.
 */
@Plugin(name = "LegacyKafkaRewrite", category = Core.CATEGORY_NAME, elementType = "rewritePolicy", printObject = true)
public final class LegacyKafkaRewritePolicy implements RewritePolicy {

    private final int maxChars;

    private LegacyKafkaRewritePolicy(final int maxChars) {
        this.maxChars = maxChars;
    }

    /**
     * @param maxStringLength {@code maxStringLength} Kafka-шаблона: копия хранит на символ больше, чтобы шаблон
     *                        обрезал строку и поставил суффикс так же, как раньше
     */
    @PluginFactory
    public static LegacyKafkaRewritePolicy create(@PluginAttribute(value = "maxStringLength", defaultInt = 5000)
                                                  final int maxStringLength) {
        return new LegacyKafkaRewritePolicy(maxStringLength + 1);
    }

    @Override
    public LogEvent rewrite(final LogEvent source) {
        if (source.getMessage() instanceof HttpLogMessage http) {
            return new Log4jLogEvent.Builder(source).setMessage(http.legacyCopy(maxChars)).build();
        }
        return source;
    }

    @Override
    public String toString() {
        return "LegacyKafkaRewrite[maxChars=" + maxChars + "]";
    }
}
