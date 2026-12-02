package uz.b2c.kapitalbank.commons.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.util.ReflectionUtils;
import uz.b2c.kapitalbank.commons.observability.MaskingRules.Rule;
import uz.b2c.kapitalbank.commons.observability.autoconfigure.ObservabilityAutoConfiguration;
import uz.b2c.kapitalbank.commons.observability.kafka.KafkaCorrelationInterceptors;
import uz.b2c.kapitalbank.commons.observability.kafka.KafkaCorrelationPostProcessor;
import uz.b2c.kapitalbank.commons.observability.log4j.MaskedExceptionResolverFactoryAccess;
import uz.b2c.kapitalbank.commons.observability.filter.HttpServerLoggingFilter;
import uz.b2c.kapitalbank.commons.observability.interceptor.CorrelationInterceptor;
import uz.b2c.kapitalbank.commons.observability.interceptor.CorrelationInterceptorAccess;
import uz.b2c.kapitalbank.commons.observability.interceptor.HttpClientLoggingInterceptor;
import uz.b2c.kapitalbank.commons.observability.masker.JsonBodyMasker;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;
import uz.b2c.kapitalbank.commons.observability.masker.MaskerAccess;

/**
 * Ревью 2026-11-27: обещания README и защиты ПДн, которые не закрывал ни один тест (мутанты выживали), и находки
 * судьи, исправленные в rc6.
 */
class Rc6FindingsTest {

    private final MaskingRules rules = MaskingRules.base();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ---------- корреляция: заголовки, которые выставил сервис, не перезаписываются ----------

    @Test
    void restTemplateKeepsCorrelationHeadersSetByService() throws Exception {
        MDC.put(Correlation.CORRELATION_ID, "from-mdc");
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("http://partner/api"));
        request.getHeaders().set(Correlation.CORRELATION_ID, "set-by-service");
        new CorrelationInterceptor().intercept(request, new byte[0], (req, body) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));
        assertThat(request.getHeaders().get(Correlation.CORRELATION_ID)).containsExactly("set-by-service");
    }

    @Test
    void kafkaProducerKeepsCorrelationHeadersSetByService() {
        MDC.put(Correlation.CORRELATION_ID, "from-mdc");
        ProducerRecord<String, String> record = new ProducerRecord<>("topic", "k", "v");
        record.headers().add(Correlation.CORRELATION_ID, "set-by-service".getBytes(StandardCharsets.UTF_8));
        ProducerRecord<String, String> sent = new KafkaCorrelationInterceptors.Producing<String, String>().onSend(record);
        assertThat(header(sent, Correlation.CORRELATION_ID)).isEqualTo("set-by-service");
        // clientDeviceId без своего значения — равен correlationId сервиса
        assertThat(header(sent, Correlation.CLIENT_DEVICE_ID)).isEqualTo("set-by-service");
        assertThat(sent.headers().headers(Correlation.CORRELATION_ID)).hasSize(1);

        ProducerRecord<String, String> fresh = new KafkaCorrelationInterceptors.Producing<String, String>()
            .onSend(new ProducerRecord<>("topic", "k", "v"));
        assertThat(header(fresh, Correlation.CORRELATION_ID)).isEqualTo("from-mdc");
    }

    @Test
    void serviceProducerInterceptorIsMergedNotReplaced() {
        // KafkaTemplate требует spring-messaging; в сервисах он есть вместе со spring-kafka
        if (!org.springframework.util.ClassUtils.isPresent("org.springframework.messaging.MessageHeaders", null)) {
            throw new org.opentest4j.TestAbortedException("spring-messaging нет на classpath");
        }
        KafkaTemplate<String, String> template = new KafkaTemplate<>(
            new DefaultKafkaProducerFactory<>(Map.of("bootstrap.servers", "localhost:1")));
        ProducerInterceptor<String, String> own = new ProducerInterceptor<>() {
            @Override
            public ProducerRecord<String, String> onSend(final ProducerRecord<String, String> record) {
                record.headers().add("own", "1".getBytes(StandardCharsets.UTF_8));
                return record;
            }

            @Override
            public void onAcknowledgement(final RecordMetadata metadata, final Exception exception) {
            }

            @Override
            public void close() {
            }

            @Override
            public void configure(final Map<String, ?> configs) {
            }
        };
        template.setProducerInterceptor(own);
        new KafkaCorrelationPostProcessor().postProcessAfterInitialization(template, "template");
        var field = ReflectionUtils.findField(KafkaTemplate.class, "producerInterceptor");
        ReflectionUtils.makeAccessible(field);
        @SuppressWarnings("unchecked")
        ProducerInterceptor<String, String> installed = (ProducerInterceptor<String, String>) ReflectionUtils.getField(field, template);
        ProducerRecord<String, String> sent = installed.onSend(new ProducerRecord<>("topic", "k", "v"));
        assertThat(sent.headers().lastHeader("own")).as("интерцептор сервиса сохранён").isNotNull();
        assertThat(sent.headers().lastHeader(Correlation.CORRELATION_ID)).as("корреляция библиотеки").isNotNull();
    }

    @Test
    void userContextGoesOnlyToConfiguredHosts() {
        CorrelationInterceptor interceptor = new CorrelationInterceptor(List.of("*.svc.cluster.local", "partner-*"));
        assertThat(CorrelationInterceptorAccess.userContextAllowed(interceptor, "cards.svc.cluster.local")).isTrue();
        assertThat(CorrelationInterceptorAccess.userContextAllowed(interceptor, "partner-humo")).isTrue();
        assertThat(CorrelationInterceptorAccess.userContextAllowed(interceptor, "evil.example.com")).isFalse();

        new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class))
            .withPropertyValues("lib.observability.correlation.user-context-hosts=*.svc.cluster.local")
            .run(context -> assertThat(CorrelationInterceptorAccess.userContextAllowed(context.getBean(CorrelationInterceptor.class), "evil.example.com"))
                .as("user-context-hosts из настроек применяется").isFalse());
    }

    // ---------- HTTP: исключения из лога и секретные заголовки ----------

    @Test
    void excludedPathsAreNotLoggedForOutgoingCalls() throws Exception {
        HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();
        MockClientHttpRequest otp = new MockClientHttpRequest(HttpMethod.POST, URI.create("http://sms/api/v1/send-otp"));
        HttpClientLoggingInterceptor interceptor = new HttpClientLoggingInterceptor(new HttpLogSettings(new HttpLogProperties()), sink);
        var response = interceptor.intercept(otp, "{\"code\":\"1234\"}".getBytes(StandardCharsets.UTF_8),
            (req, body) -> new MockClientHttpResponse("{}".getBytes(StandardCharsets.UTF_8), HttpStatus.BAD_REQUEST));
        response.getBody().readAllBytes();
        response.close();
        assertThat(sink.events).as("обмены с одноразовыми кодами не логируются").isEmpty();
        // тот же вызов на обычный путь — логируется: проверка выше не проходит пустой
        MockClientHttpRequest other = new MockClientHttpRequest(HttpMethod.POST, URI.create("http://sms/api/v1/send"));
        var logged = interceptor.intercept(other, "{}".getBytes(StandardCharsets.UTF_8),
            (req, body) -> new MockClientHttpResponse("{}".getBytes(StandardCharsets.UTF_8), HttpStatus.BAD_REQUEST));
        logged.getBody().readAllBytes();
        logged.close();
        assertThat(sink.events).hasSize(1);
    }

    @Test
    void phoneAndApiKeyHeadersAreNeverLogged() {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setAllowedHeaders(java.util.Set.of("x-client-phone", "x-api-key", "x-apikey", "x-request-id"));
        HttpLogMessage message = new HttpLogMessage("t");
        new HttpLogSettings(properties).addRequestHeaders(message,
            List.of("X-Client-Phone", "X-Api-Key", "X-ApiKey", "X-Request-ID"), name -> List.of("secret-" + name));
        assertThat(message.getData()).containsOnlyKeys("http.request.header.x-request-id");
    }

    // ---------- маскирование значений ----------

    @Test
    void valueRulesKeepTheirPromises() {
        // TAIL: значение из 4 символов скрывается целиком, а не показывается «последними 4»
        assertThat(MaskerAccess.maskTail("1234")).isEqualTo("***");
        assertThat(MaskerAccess.maskTail("12345")).isEqualTo("***2345");
        // URL: без учётных данных
        assertThat(MaskerAccess.maskUrl("https://user:pass@host.uz/p?a=1")).doesNotContain("pass").doesNotContain("user:");
        // код подтверждения — 4–8 цифр в любом виде (README)
        for (String code : List.of("1234", "123456", "1234567", "12345678")) {
            assertThat(MaskerAccess.maskValue(Rule.DIGITS, code, false, rules)).as(code).isEqualTo("***");
        }
        assertThat(MaskerAccess.maskValue(Rule.DIGITS, "CARD_EXPIRED", true, rules)).isEqualTo("CARD_EXPIRED");
    }

    @Test
    void truncatedFormDropsTheCutPair() {
        HttpLogProperties properties = new HttpLogProperties();
        properties.setMaxBodyBytes(256);
        // поле не из словаря: номер в нём ловит только маскер текста, а оборванный номер (12 цифр) он не узнаёт
        String form = "a=" + "x".repeat(230) + "&comment=8600 1234 5678 1233&b=2";
        String rendered = new HttpLogSettings(properties).renderBody(form.getBytes(StandardCharsets.UTF_8),
            "application/x-www-form-urlencoded");
        assertThat(rendered).doesNotContain("8600").doesNotContain("comment").endsWith(LogTextMasker.TRUNCATED_MARK);
    }

    @Test
    void invalidCharsetDoesNotEraseTheRecord() throws Exception {
        // ревью 2026-11-27 (C-H3): клиент заголовком charset прятал свой запрос из лога
        HttpServerLoggingFilterTest.RecordingSink sink = new HttpServerLoggingFilterTest.RecordingSink();
        org.springframework.mock.web.MockHttpServletRequest request =
            new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        request.setContentType("text/plain; charset=bad name");
        request.setContent("card 8600123456781233".getBytes(StandardCharsets.UTF_8));
        new HttpServerLoggingFilter(new HttpLogSettings(new HttpLogProperties()), sink).doFilter(request,
            new org.springframework.mock.web.MockHttpServletResponse(),
            (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res).setStatus(400));
        HttpLogMessage message = sink.single(Level.WARN);
        assertThat(message.get("http.request.body.content")).contains("860012******1233");
    }

    @Test
    void causedByBlocksSurviveStackTruncation() {
        IllegalStateException cause = new IllegalStateException("root cause");
        RuntimeException thrown = new RuntimeException("wrapper", cause);
        String stack = MaskedExceptionResolverFactoryAccess.stackTrace(thrown,
            List.of("uz.b2c.kapitalbank.commons.observability.Rc6FindingsTest"), "\t... [truncated]");
        assertThat(stack).contains("Caused by: java.lang.IllegalStateException: root cause");
    }

    // ---------- корпус обходов из проб ревью A (2026-11-27) ----------

    @Test
    void reviewACorpusDoesNotLeak() {
        // номер 8600 1234 5678 1233: в выводе не должно быть средних групп
        for (String text : List.of(
            "Перевод 102.00 8600 1234 5678 1233", "Перевод 110.00 8600 1234 5678 1233", "27.11.2026 8600 1234 5678 1233",
            "+998 90 123 45 67 8600 1234 5678 1233", "1 2 3 4 5 6 8600 1234 5678 1233",
            "card 8600\u00A01234\u00A05678\u00A01233", "card 8600\u202F1234\u202F5678\u202F1233",
            "card 8600\t1234\t5678\t1233", "card 8600/1234/5678/1233", "card 8600_1234_5678_1233",
            "card 8600,1234,5678,1233", "N8600 1234 5678 1233", "card 8600-1234-5678-1233x",
            // путь в теле страницы ошибки и заголовок HTTP, прочитанный как Latin-1 (UTF-8 NBSP → «Â» + NBSP)
            "/api/cards/8600%201234%205678%201233", "8600\u00C2\u00A01234\u00C2\u00A05678\u00C2\u00A01233")) {
            String masked = LogTextMasker.mask(text, rules);
            assertThat(masked).as(text).doesNotContain("1234").doesNotContain("5678");
        }
        assertThat(LogTextMasker.mask("SOAP request: <param name=\"cvv\">123</param><param name=\"pin\">4321</param>", rules))
            .doesNotContain(">123<").doesNotContain(">4321<");
        assertThat(LogTextMasker.mask("<Property Key=\"Password\" Value=\"S3cr3t!\"/>", rules)).doesNotContain("S3cr3t");
        assertThat(LogTextMasker.mask("&lt;param name=&quot;cvv&quot;&gt;123&lt;/param&gt;", rules)).doesNotContain("&gt;123&lt;");
        assertThat(LogTextMasker.maskPath("/api/v1/cards/8600%201234%205678%201233/balance")).doesNotContain("1234%205678");

        JsonBodyMasker json = new JsonBodyMasker(rules);
        for (String body : List.of("{\"name\":\"cvv\",\"\\u0076alue\":\"123\"}",
            "{\"pinNumber\":\"4321\",\"pin_number\":4321,\"cardExp\":\"12/27\"}",
            "{\"to\":8600123456781233.0,\"to2\":8.600123456781233E15}",
            "{\"comment\":\"Оплата 150.00 8600 1234 5678 1233\"}")) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            String masked = json.mask(bytes, bytes.length, false);
            assertThat(masked).as(body).doesNotContain("\"123\"").doesNotContain("4321").doesNotContain("12/27")
                .doesNotContain("8.600123456781233E15").doesNotContain("1234 5678");
        }
        HttpLogSettings settings = new HttpLogSettings(new HttpLogProperties());
        byte[] text = ("x".repeat(4090) + " 8600.1234.5678.1233").getBytes(StandardCharsets.UTF_8);
        assertThat(settings.renderBody(text, "text/plain")).doesNotContain("1234.5678").doesNotContain("8600.1234");
    }

    private static String header(final ProducerRecord<String, String> record, final String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
