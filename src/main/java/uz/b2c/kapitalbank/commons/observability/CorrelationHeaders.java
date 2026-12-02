package uz.b2c.kapitalbank.commons.observability;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Из каких заголовков берутся идентификаторы входящего запроса. Нужны два набора, потому что на краю и внутри
 * периметра запрос приходит по-разному.
 * <ul>
 *   <li>Сервис за gateway получает {@code correlationId} и {@code clientDeviceId} — их проставил вызывающий
 *       сервис или сам gateway.</li>
 *   <li>Gateway — это край: мобильное приложение присылает идентификатор запроса в {@code X-Request-Id}, а
 *       устройство — в {@code DeviceId}. Так читала прежняя реактивная библиотека
 *       ({@code TraceInfoFilter} из observability-react-autoconfiguration), поэтому сквозная корреляция
 *       от приложения до сервисов сохраняется при замене библиотеки.</li>
 * </ul>
 * Порядок в списке — порядок поиска: первое непустое значение и становится идентификатором. Списки задаются
 * свойствами {@code lib.observability.correlation.id-headers} и {@code .device-id-headers}.
 */
public final class CorrelationHeaders {

    /** Идентификатор запроса от мобильного приложения; его читала прежняя реактивная библиотека. */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    public static final List<String> DEFAULT_ID_HEADERS =
        List.of(Correlation.CORRELATION_ID, REQUEST_ID_HEADER);

    public static final List<String> DEFAULT_DEVICE_ID_HEADERS =
        List.of(Correlation.CLIENT_DEVICE_ID, Correlation.DEVICE_ID_HEADER);

    private final List<String> idHeaders;
    private final List<String> deviceIdHeaders;

    public CorrelationHeaders(final List<String> idHeaders, final List<String> deviceIdHeaders) {
        this.idHeaders = idHeaders == null || idHeaders.isEmpty() ? DEFAULT_ID_HEADERS : List.copyOf(idHeaders);
        this.deviceIdHeaders = deviceIdHeaders == null || deviceIdHeaders.isEmpty()
            ? DEFAULT_DEVICE_ID_HEADERS : List.copyOf(deviceIdHeaders);
    }

    public static CorrelationHeaders defaults() {
        return new CorrelationHeaders(DEFAULT_ID_HEADERS, DEFAULT_DEVICE_ID_HEADERS);
    }

    /** correlationId: первое непустое значение из {@code id-headers}, иначе новый идентификатор. */
    public String correlationId(final UnaryOperator<String> header) {
        return Correlation.sanitizeOrNew(first(header, idHeaders));
    }

    /**
     * clientDeviceId: первое непустое значение из {@code device-id-headers}, а если устройство не прислано —
     * correlationId, как делали и прежняя реактивная, и прежняя сервлетная библиотека.
     */
    public String clientDeviceId(final UnaryOperator<String> header, final String correlationId) {
        String value = Correlation.sanitize(first(header, deviceIdHeaders));
        return value != null ? value : correlationId;
    }

    public List<String> idHeaders() {
        return idHeaders;
    }

    public List<String> deviceIdHeaders() {
        return deviceIdHeaders;
    }

    private static String first(final UnaryOperator<String> header, final List<String> names) {
        for (String name : names) {
            String value = Correlation.sanitize(header.apply(name));
            if (value != null) {
                return value;
            }
        }
        return null;
    }
}
