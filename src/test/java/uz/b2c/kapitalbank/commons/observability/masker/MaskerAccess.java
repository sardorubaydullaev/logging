package uz.b2c.kapitalbank.commons.observability.masker;

import uz.b2c.kapitalbank.commons.observability.MaskingRules;
import uz.b2c.kapitalbank.commons.observability.MaskingRules.Rule;

/** Доступ к правилам маскера из тестов другого пакета. */
public final class MaskerAccess {

    private MaskerAccess() {
    }

    public static String maskTail(final String text) {
        return LogTextMasker.maskTail(text);
    }

    public static String maskUrl(final String text) {
        return LogTextMasker.maskUrl(text);
    }

    public static String maskValue(final Rule rule, final String value, final boolean quoted,
                                   final MaskingRules rules) {
        return LogTextMasker.maskValue(rule, value, quoted, rules);
    }
}
