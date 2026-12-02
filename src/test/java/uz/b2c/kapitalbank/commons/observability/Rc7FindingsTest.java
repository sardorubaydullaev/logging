package uz.b2c.kapitalbank.commons.observability;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import uz.b2c.kapitalbank.commons.observability.filter.HttpServerLoggingFilter;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;
import uz.b2c.kapitalbank.commons.observability.wrapper.CapturingResponseWrapper;
import uz.b2c.kapitalbank.commons.observability.wrapper.WrapperAccess;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Судья 2026-11-29: регрессии rc6 (R6-1…R6-5) и выжившие мутанты (R06–R12). Перемаскирование проверяется с бюджетом:
 * доля испорченных обычных значений не выше, чем в rc5.
 */
class Rc7FindingsTest {

    private final MaskingRules rules = MaskingRules.base();

    // ---------- R6-2: списки, таблицы и координаты — не номер карты ----------

    @Test
    void listsTablesAndCoordinatesAreNotMasked() {
        String[] samples = {
            "ids=[22537, 30871, 89866, 84571, 92151, 51743, 22144, 97552, 89095, 17065]",
            "amounts: 78705.86, 61374.24, 42934.75, 60529.33",
            "branch at 43.980680, 69.335262",
            "863373\n174167\n266321\n316436\n837000\n480805",
            "738912\r\n575731\r\n603729\r\n316840",
            "738912\r575731\r603729\r316840\r550960\r676155"};
        for (String sample : samples) {
            assertThat(LogTextMasker.mask(sample, rules)).as(sample).isEqualTo(sample);
        }
    }

    @Test
    void cardInsideAListIsStillMasked() {
        assertThat(LogTextMasker.mask("amounts: 50177.97, 2715.86, card 4890 8503 6967 2103, 22796.71", rules))
            .isEqualTo("amounts: 50177.97, 2715.86, card 4890 85** **** 2103, 22796.71");
        assertThat(LogTextMasker.mask("card\n8600 1234 5678 1233\nsum 100.00", rules))
            .isEqualTo("card\n8600 12** **** 1233\nsum 100.00");
        // соседи через «, » не сдвигают окно номера
        assertThat(LogTextMasker.mask("8600 1234 5678 1233, 4111 1111 1111 1111", rules))
            .isEqualTo("8600 12** **** 1233, 4111 11** **** 1111");
    }

    /** Бюджет ложных срабатываний: обычные значения портятся не чаще, чем в rc5 (судья 2026-11-29, J2OverMask). */
    @Test
    void falsePositiveBudget() {
        Random random = new Random(42);
        Map<String, Supplier<String>> kinds = new LinkedHashMap<>();
        Map<String, Double> budget = new LinkedHashMap<>();
        kinds.put("timestamp", () -> String.format("2026-%02d-%02d %02d:%02d:%02d.%03d", 1 + random.nextInt(12),
            1 + random.nextInt(28), random.nextInt(24), random.nextInt(60), random.nextInt(60), random.nextInt(1000)));
        budget.put("timestamp", 0.0);
        kinds.put("amount", () -> String.format("amount=%,d.%02d", random.nextInt(1_000_000_000), random.nextInt(100)));
        budget.put("amount", 0.0);
        kinds.put("accounts", () -> "from " + digits(random, "20208", 15) + " to " + digits(random, "22618", 15));
        budget.put("accounts", 0.0);
        kinds.put("ids", () -> "ids=" + list(random, 3 + random.nextInt(8), 4 + random.nextInt(5), ", "));
        budget.put("ids", 0.0);
        kinds.put("amounts", () -> {
            StringBuilder b = new StringBuilder("amounts: ");
            for (int i = 0, k = 3 + random.nextInt(5); i < k; i++) {
                b.append(i > 0 ? ", " : "").append(1 + random.nextInt(99_999)).append('.')
                    .append(String.format("%02d", random.nextInt(100)));
            }
            return b.toString();
        });
        budget.put("amounts", 0.0);
        kinds.put("coordinates", () -> String.format("branch at %d.%06d, %d.%06d", 37 + random.nextInt(8),
            random.nextInt(1_000_000), 56 + random.nextInt(18), random.nextInt(1_000_000)));
        budget.put("coordinates", 0.0);
        kinds.put("table", () -> list(random, 6, 6, "\n"));
        budget.put("table", 0.0);
        kinds.put("transfer", () -> String.format("Transfer amount %d %03d %03d.00 UZS from %s to %s rrn %s stan %s",
            1 + random.nextInt(99), random.nextInt(1000), random.nextInt(1000), digits(random, "20208", 15),
            digits(random, "22618", 15), digits(random, "4", 11), digits(random, "", 6)));
        budget.put("transfer", 0.0);
        // проверка Луна верна у каждого десятого числа: epoch и длинные идентификаторы — как в rc5
        kinds.put("epoch", () -> "ts=" + (1_764_000_000_000L + (long) (random.nextDouble() * 999_999_999L)));
        budget.put("epoch", 11.0);
        kinds.put("uuid", () -> "requestId=" + new UUID(random.nextLong(), random.nextLong()));
        budget.put("uuid", 0.5);
        for (Map.Entry<String, Supplier<String>> kind : kinds.entrySet()) {
            int changed = 0;
            int n = 5000;
            for (int i = 0; i < n; i++) {
                String in = kind.getValue().get();
                if (!LogTextMasker.mask(in, rules).equals(in)) {
                    changed++;
                }
            }
            assertThat(100.0 * changed / n).as("доля испорченных значений «%s», %%", kind.getKey())
                .isLessThanOrEqualTo(budget.get(kind.getKey()));
        }
    }

    // ---------- R6-1: телефон перед номером карты ----------

    @Test
    void phoneBeforeCardIsMasked() {
        assertThat(LogTextMasker.mask("+998 90 729 96 78 8600 0509 4360 3722", rules))
            .doesNotContain("998 90 729").endsWith("3722");
        // ложное совпадение захватило телефон целиком: телефон всё равно по своему правилу
        assertThat(LogTextMasker.mask("+998 99 097 53 46 8600 6500 4774 1219", rules)).startsWith("+*** ** ***");
        Random random = new Random(1);
        for (int i = 0; i < 5000; i++) {
            String phone = String.format("+998 %02d %03d %02d %02d", 90 + random.nextInt(10), random.nextInt(1000),
                random.nextInt(100), random.nextInt(100));
            String pan = pan(random);
            String in = phone + (random.nextBoolean() ? " " : ", ") + pan.substring(0, 4) + " " + pan.substring(4, 8)
                + " " + pan.substring(8, 12) + " " + pan.substring(12);
            String out = LogTextMasker.mask(in, rules);
            // первые 8 цифр телефона (998 + код + номер) не видны никогда
            assertThat(out.substring(0, phone.length() - 5)).as(in).doesNotContainPattern("\\d{3} \\d{2} \\d{3}");
            assertThat(out.substring(1, 4)).as(in).isEqualTo("***");
            // середина номера карты скрыта
            assertThat(out).as(in).doesNotContain(pan.substring(6, 12));
        }
    }

    // ---------- R6-3: обрыв клиента виден через checkError() ----------

    @Test
    void checkErrorSeesClientAbort() throws Exception {
        assertThat(checkErrorAfterBrokenPipe(false)).isTrue();
        assertThat(checkErrorAfterBrokenPipe(true)).isTrue();
    }

    private static boolean checkErrorAfterBrokenPipe(final boolean wrap) throws IOException {
        OutputStream broken = new OutputStream() {
            @Override
            public void write(final int b) throws IOException {
                throw new IOException("Broken pipe");
            }
        };
        PrintWriter container = new PrintWriter(broken, false);
        HttpServletResponse raw = (HttpServletResponse) Proxy.newProxyInstance(Rc7FindingsTest.class.getClassLoader(),
            new Class<?>[] {HttpServletResponse.class}, (p, m, a) -> switch (m.getName()) {
                case "getWriter" -> container;
                case "getCharacterEncoding" -> "UTF-8";
                case "isCommitted" -> false;
                default -> null;
            });
        HttpServletResponse response = wrap ? new CapturingResponseWrapper(raw, 4096) : raw;
        PrintWriter writer = response.getWriter();
        writer.print("chunk");
        writer.flush();
        return writer.checkError();
    }

    // ---------- выжившие мутанты судьи ----------

    @Test
    void longTextCutInsideCardDoesNotLeak() {
        // R06: обрезка текста больше 32 КБ посреди номера — оборванный хвост из цифр не попадает в лог
        for (int offset = 1; offset < 16; offset++) {
            String text = "x".repeat(LogTextMasker.MAX_LENGTH - offset) + "8600123456781233 tail";
            assertThat(LogTextMasker.mask(text, rules)).as("offset %s", offset).doesNotContain("8600123");
        }
    }

    @Test
    void rawReadTruncatedFormDropsTheCutPair() throws Exception {
        // R07: приложение читает форму сырым потоком (проверка подписи), захват оборван на лимите
        HttpLogProperties properties = new HttpLogProperties();
        properties.setMaxBodyBytes(256);
        HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/callback");
        request.setContentType("application/x-www-form-urlencoded");
        // форма больше FORM_LIMIT: заранее целиком не читается, захват обрывается на лимите посреди номера
        request.setContent(("a=" + "x".repeat(230) + "&comment=8600 1234 5678 1233&b=" + "y".repeat(WrapperAccess.FORM_LIMIT))
            .getBytes(StandardCharsets.UTF_8));
        new HttpServerLoggingFilter(new HttpLogSettings(properties), sink).doFilter(request, new MockHttpServletResponse(),
            (req, res) -> {
                req.getInputStream().readAllBytes();
                ((HttpServletResponse) res).setStatus(400);
            });
        String content = (String) sink.single(Level.WARN).get("http.request.body.content");
        assertThat(content).doesNotContain("8600").doesNotContain("comment").endsWith(LogTextMasker.TRUNCATED_MARK);
    }

    @Test
    void resetBufferDropsTheDraftFromTheLog() throws Exception {
        // R08: тело, отменённое resetBuffer(), клиент не получает — и в лог оно не идёт
        CapturingResponseWrapper response = new CapturingResponseWrapper(new MockHttpServletResponse(), 4096);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write("DRAFT-WITH-SECRET;");
        response.resetBuffer();
        response.getWriter().write("final");
        response.getWriter().flush();
        assertThat(new String(response.capture().buffer(), 0, response.capture().size(), StandardCharsets.UTF_8))
            .isEqualTo("final");
    }

    @Test
    void sendErrorWithMessageDropsThePartialBody() throws Exception {
        // R09: то же для sendError(int, String) — тело напишет страница ошибки
        for (boolean withMessage : new boolean[] {false, true}) {
            CapturingResponseWrapper response = new CapturingResponseWrapper(new MockHttpServletResponse(), 4096);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write("partial-body");
            if (withMessage) {
                response.sendError(409, "conflict");
            } else {
                response.sendError(409);
            }
            assertThat(response.capture().size()).as("sendError with message: %s", withMessage).isZero();
        }
    }

    @Test
    void bytesPastTheCaptureLimitAreCounted() throws Exception {
        // R10: в app-размере ответа учтены и байты сверх лимита захвата
        HttpLogProperties properties = new HttpLogProperties();
        properties.setMaxBodyBytes(256);
        HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();
        new HttpServerLoggingFilter(new HttpLogSettings(properties), sink).doFilter(
            new MockHttpServletRequest("GET", "/report"), new MockHttpServletResponse(), (req, res) -> {
                ((HttpServletResponse) res).setStatus(500);
                res.setContentType("text/plain;charset=UTF-8");
                // мелкими записями: после заполнения захвата байты только считаются
                for (int i = 0; i < 5000; i++) {
                    res.getWriter().write("я");
                }
            });
        assertThat(sink.single(Level.ERROR).get(HttpLogFields.RESPONSE_BODY_APP_SIZE)).hasToString("10000");
    }

    // ---------- генераторы ----------

    private static String pan(final Random random) {
        StringBuilder b = new StringBuilder("8600");
        while (b.length() < 15) {
            b.append(random.nextInt(10));
        }
        for (int d = 0; d < 10; d++) {
            if (LogTextMasker.isPan(b.toString() + d)) {
                return b.toString() + d;
            }
        }
        throw new IllegalStateException();
    }

    private static String digits(final Random random, final String prefix, final int more) {
        StringBuilder b = new StringBuilder(prefix);
        for (int i = 0; i < more; i++) {
            b.append(random.nextInt(10));
        }
        return b.toString();
    }

    private static String list(final Random random, final int k, final int len, final String sep) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < k; i++) {
            b.append(i > 0 ? sep : "").append(1 + random.nextInt(9)).append(digits(random, "", len - 1));
        }
        return b.toString();
    }
}
