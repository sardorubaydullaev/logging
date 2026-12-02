package uz.b2c.kapitalbank.commons.observability;

import org.apache.logging.log4j.Level;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;

/**
 * Итог HTTP-обмена, одинаковый для всех видов транспорта: уровень записи, {@code error.type} и метод для
 * краткого описания. Класс не зависит ни от servlet, ни от WebFlux, поэтому его используют и сервлетный фильтр,
 * и реактивный, и интерцепторы исходящих вызовов.
 */
public final class HttpLogOutcome {

    public static final int CLIENT_ERROR = 400;
    public static final int SERVER_ERROR = 500;

    private HttpLogOutcome() {
    }

    /** Успех — INFO, 4xx — WARN, 5xx и исключение — ERROR. */
    public static Level levelOf(final boolean failed, final int status) {
        Level level = Level.INFO;
        if (failed || status >= SERVER_ERROR) {
            level = Level.ERROR;
        } else if (status >= CLIENT_ERROR) {
            level = Level.WARN;
        }
        return level;
    }

    /** {@code error.type} по OpenTelemetry: класс исключения. */
    public static String errorType(final Throwable failure) {
        return failure.getClass().getName();
    }

    /** Метод для message: нестандартный — через маскер, как в {@code http.request.method_original}. */
    public static String summaryMethod(final String method) {
        return HttpLogSettings.knownMethod(method) ? method : LogTextMasker.maskOrPlaceholder(method);
    }
}
