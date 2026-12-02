package uz.b2c.kapitalbank.commons.observability.log4j;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.plugins.Plugin;
import org.apache.logging.log4j.core.pattern.ConverterKeys;
import org.apache.logging.log4j.core.pattern.LogEventPatternConverter;
import org.apache.logging.log4j.core.pattern.PatternConverter;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;

/**
 * {@code %maskedEx} для текстового формата: стек исключения после маскирования ПДн. Встроенный вывод исключения
 * PatternLayout (по умолчанию дописывается к каждой строке) печатал сообщение и стек как есть — номер карты и
 * {@code cvv=123} уходили открыто (ревью 2026-11-27, N1). В шаблоне библиотеки он отключён
 * ({@code alwaysWriteExceptions="false"}).
 */
@Plugin(name = "MaskedExceptionPatternConverter", category = PatternConverter.CATEGORY)
@ConverterKeys({"maskedEx"})
public final class MaskedExceptionPatternConverter extends LogEventPatternConverter {

    private static final MaskedExceptionPatternConverter INSTANCE = new MaskedExceptionPatternConverter();

    private MaskedExceptionPatternConverter() {
        super("maskedEx", "throwable");
    }

    public static MaskedExceptionPatternConverter newInstance(final String[] options) {
        return INSTANCE;
    }

    @Override
    public void format(final LogEvent event, final StringBuilder toAppendTo) {
        Throwable thrown = event.getThrown();
        if (thrown == null) {
            return;
        }
        StringWriter stack = new StringWriter(1024);
        thrown.printStackTrace(new PrintWriter(stack));
        toAppendTo.append(System.lineSeparator()).append(LogTextMasker.maskOrPlaceholder(stack.toString()));
    }

    @Override
    public boolean handlesThrowable() {
        return true;
    }
}
