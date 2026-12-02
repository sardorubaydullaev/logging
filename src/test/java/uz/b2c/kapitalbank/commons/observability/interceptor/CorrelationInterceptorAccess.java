package uz.b2c.kapitalbank.commons.observability.interceptor;

/** Доступ к проверке хостов из тестов другого пакета. */
public final class CorrelationInterceptorAccess {

    private CorrelationInterceptorAccess() {
    }

    public static boolean userContextAllowed(final CorrelationInterceptor interceptor, final String host) {
        return interceptor.userContextAllowed(host);
    }
}
