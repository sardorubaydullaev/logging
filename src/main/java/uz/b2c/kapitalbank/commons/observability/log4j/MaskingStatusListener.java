package uz.b2c.kapitalbank.commons.observability.log4j;

import java.io.PrintStream;
import java.time.Instant;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.status.StatusData;
import org.apache.logging.log4j.status.StatusListener;
import org.apache.logging.log4j.status.StatusLogger;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;

/**
 * Служебные сообщения самого log4j (ошибки аппендеров, недоступная Kafka) — одной JSON-строкой в stderr, с
 * маскированием. Встроенный слушатель log4j печатает их как есть в stdout: там оказывались пароль SASL из настроек
 * Kafka-продюсера и строки не в JSON посреди записей для Vector. Конфигурации библиотеки задают {@code status="off"},
 * а этот слушатель регистрируется один раз до их загрузки.
 */
public final class MaskingStatusListener implements StatusListener {

    private static final MaskingStatusListener INSTANCE = new MaskingStatusListener(System.err, Level.WARN);
    private static volatile boolean registered;

    private final PrintStream out;
    private final Level level;

    MaskingStatusListener(final PrintStream out, final Level level) {
        this.out = out;
        this.level = level;
    }

    /** Регистрирует слушатель в StatusLogger, если ещё не зарегистрирован. */
    public static void register() {
        if (!registered) {
            synchronized (MaskingStatusListener.class) {
                if (!registered) {
                    StatusLogger.getLogger().registerListener(INSTANCE);
                    registered = true;
                }
            }
        }
    }

    @Override
    public void log(final StatusData data) {
        StringBuilder message = new StringBuilder(String.valueOf(data.getMessage().getFormattedMessage()));
        Throwable thrown = data.getThrowable();
        if (thrown != null) {
            message.append(": ").append(thrown);
        }
        out.println(format(Instant.ofEpochMilli(data.getTimestamp()), data.getLevel(), message.toString()));
    }

    static String format(final Instant time, final Level level, final String message) {
        return "{\"@timestamp\":\"" + time + "\",\"level\":\"" + level.name()
            + "\",\"otel.scope.name\":\"org.apache.logging.log4j.status\",\"message\":\""
            + escape(LogTextMasker.maskOrPlaceholder(message)) + "\"}";
    }

    private static String escape(final String text) {
        StringBuilder result = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (c < 0x20) {
                        result.append(String.format("\\u%04x", (int) c));
                    } else {
                        result.append(c);
                    }
                }
            }
        }
        return result.toString();
    }

    @Override
    public Level getStatusLevel() {
        return level;
    }

    @Override
    public void close() {
        // System.err не закрывается
    }
}
