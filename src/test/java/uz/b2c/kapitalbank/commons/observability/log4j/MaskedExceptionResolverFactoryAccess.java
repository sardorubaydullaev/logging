package uz.b2c.kapitalbank.commons.observability.log4j;

import java.util.List;

/** Доступ к обрезке стека из тестов другого пакета. */
public final class MaskedExceptionResolverFactoryAccess {

    private MaskedExceptionResolverFactoryAccess() {
    }

    public static String stackTrace(final Throwable thrown, final List<String> points, final String suffix) {
        return MaskedExceptionResolverFactory.stackTrace(thrown, points, suffix);
    }
}
