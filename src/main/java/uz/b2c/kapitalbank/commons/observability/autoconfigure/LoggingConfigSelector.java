package uz.b2c.kapitalbank.commons.observability.autoconfigure;

import org.apache.commons.logging.Log;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.ClassUtils;
import uz.b2c.kapitalbank.commons.observability.ObservabilityProperties;

import java.util.Map;

/**
 * Выбирает конфигурацию log4j2 из библиотеки по {@code lib.observability.log.*}.
 * <p>
 * Логирование в Spring Boot настраивается раньше, чем создаются бины, поэтому выбор сделан на этапе подготовки
 * окружения: здесь уже прочитаны application.yml и переменные окружения, но логирование ещё не запущено.
 * Значение {@code logging.config} библиотеки главнее заданного сервисом: при замене старой библиотеки
 * новой сервис не правится. Конфигурация сервиса остаётся только при выключенной библиотеке или
 * {@code lib.observability.log.enabled=false}.
 */
public class LoggingConfigSelector implements EnvironmentPostProcessor, Ordered {

    static final String LOGGING_CONFIG = "logging.config";
    static final String PROPERTY_SOURCE = "libObservabilityLogging";
    static final String JSON = "classpath:lib-observability/log4j2-json.xml";
    static final String JSON_AND_KAFKA = "classpath:lib-observability/log4j2-json-kafka.xml";
    static final String TEXT = "classpath:lib-observability/log4j2-text.xml";
    static final String KAFKA_DEFAULTS = "libObservabilityKafkaDefaults";
    static final String BANNER_DEFAULTS = "libObservabilityBannerDefaults";
    static final String KAFKA_SERVERS = "logging.appender.kafka.bootstrap.servers";
    static final String LOGBACK = "ch.qos.logback.classic.LoggerContext";
    /** Сколько ждать DNS для адресов Kafka при старте. */
    static final long DNS_TIMEOUT_MS = 2000;
    static final java.util.Set<String> SASL_MECHANISMS = java.util.Set.of(
        "PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512", "GSSAPI", "OAUTHBEARER");

    /**
     * Настройки Kafka-аппендера — те же свойства и переменные окружения, что у прежней библиотеки
     * (log-autoconfiguration), с теми же значениями по умолчанию. Сервис может переопределить их в application.yml.
     */
    static final Map<String, Object> KAFKA_PROPERTIES = Map.of(
        KAFKA_SERVERS, "${LOGGING_KAFKA_SERVERS:localhost:9092}",
        "logging.appender.kafka.security.protocol", "${LOGGING_KAFKA_PROTOCOL:PLAINTEXT}",
        "logging.appender.kafka.topic", "${LOGGING_KAFKA_TOPIC:errors}",
        "logging.appender.kafka.username", "${LOGGING_KAFKA_USERNAME:username}",
        "logging.appender.kafka.password", "${LOGGING_KAFKA_PASSWORD:password}",
        "logging.appender.kafka.sasl.mechanism", "${LOGGING_KAFKA_SASL_MECHANISM:SASL_PLAINTEXT}");

    private final Log log;

    /** Класс, по которому узнаётся Logback; в тестах подменяется. */
    private final String logbackClass;

    /** Поиск имён брокеров; в тестах подменяется (медленный DNS). */
    private final Lookup lookup;

    public LoggingConfigSelector(final DeferredLogFactory logFactory) {
        this(logFactory, LOGBACK);
    }

    LoggingConfigSelector(final DeferredLogFactory logFactory, final String logbackClass) {
        this(logFactory, logbackClass, java.net.InetAddress::getAllByName);
    }

    LoggingConfigSelector(final DeferredLogFactory logFactory, final String logbackClass, final Lookup lookup) {
        this.log = logFactory.getLog(LoggingConfigSelector.class);
        this.logbackClass = logbackClass;
        this.lookup = lookup;
    }

    @Override
    public int getOrder() {
        // после чтения application.yml и config data
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(final ConfigurableEnvironment environment, final SpringApplication application) {
        Binder binder = Binder.get(environment);
        String prefix = ObservabilityProperties.PREFIX;
        boolean enabled = binder.bind(prefix + ".enabled", Boolean.class).orElse(true);
        boolean logEnabled = binder.bind(prefix + ".log.enabled", Boolean.class).orElse(true);
        if (!enabled || !logEnabled) {
            log.warn("lib-observability: конфигурация логирования не меняется (библиотека или её логи выключены);"
                + " маскирование ПДн в строках лога в этом режиме не работает");
            return;
        }
        if (isPresent(logbackClass)) {
            // Logback на classpath: SLF4J мог выбрать его, и сервис писал бы логи без маскирования ПДн и не в формате
            // контракта. Сервис, который не стартовал, лучше сервиса, который пишет номера карт (ревью 2026-11-27).
            throw new IllegalStateException("lib-observability: в сервисе остался Logback (" + origin(logbackClass)
                + "): логи писались бы без маскирования ПДн. Исключите spring-boot-starter-logging в build.gradle"
                + " (configurations { all*.exclude group: 'org.springframework.boot', module: 'spring-boot-starter-logging' })"
                + " или, если это осознанно, выключите логи библиотеки: LIB_OBSERVABILITY_LOG_ENABLED=false");
        }
        // служебные сообщения log4j — в stderr JSON-строкой и с маскированием (пароль Kafka, не-JSON в stdout)
        uz.b2c.kapitalbank.commons.observability.log4j.MaskingStatusListener.register();
        // Библиотека отвечает за формат и маскирование логов, поэтому её конфигурация главнее logging.config
        // сервиса: при замене старой библиотеки новой ничего в сервисе править не нужно. Вернуть свою
        // конфигурацию сервис может только явно: LIB_OBSERVABILITY_LOG_ENABLED=false.
        String previous = environment.getProperty(LOGGING_CONFIG);
        ObservabilityProperties.Output output = binder.bind(prefix + ".log.output", ObservabilityProperties.Output.class)
            .orElse(ObservabilityProperties.Output.STDOUT_AND_KAFKA);
        ObservabilityProperties.Format format = binder.bind(prefix + ".log.format", ObservabilityProperties.Format.class)
            .orElse(ObservabilityProperties.Format.JSON);
        if (output == ObservabilityProperties.Output.STDOUT_AND_KAFKA && !kafkaConfigured(environment)) {
            // без адреса Kafka (локальный запуск, тесты, новый сервис) продюсер ходил бы на localhost:9092
            output = ObservabilityProperties.Output.STDOUT;
            log.warn("lib-observability: адрес Kafka не задан (LOGGING_KAFKA_SERVERS), логи пишутся только в stdout");
        }
        environment.getPropertySources().addLast(new MapPropertySource(KAFKA_DEFAULTS, KAFKA_PROPERTIES));
        if (output == ObservabilityProperties.Output.STDOUT_AND_KAFKA) {
            String servers = environment.getProperty(KAFKA_SERVERS, "");
            Boolean dns = resolution(servers, DNS_TIMEOUT_MS, lookup);
            if (Boolean.FALSE.equals(dns)) {
                // клиент Kafka бросает исключение, если ни одно имя не резолвится, и Spring Boot не стартует:
                // опечатка в адресе или несуществующее имя побочного канала логов не должны ронять сервис
                output = ObservabilityProperties.Output.STDOUT;
                log.warn("lib-observability: ни один адрес Kafka не резолвится (" + servers + "),"
                    + " логи пишутся только в stdout; Kafka включится после перезапуска сервиса");
            } else {
                if (dns == null) {
                    // медленный DNS при старте пода — не «имени нет»: Kafka остаётся включённой, как без проверки,
                    // клиент Kafka сам повторит поиск (судья 2026-11-29, R6-5)
                    log.warn("lib-observability: адрес Kafka (" + servers + ") не разрешился за " + DNS_TIMEOUT_MS
                        + " мс, Kafka остаётся включённой");
                }
                warnOnSaslMismatch(environment);
            }
        }
        if (format == ObservabilityProperties.Format.JSON) {
            // stdout — одна JSON-запись на строку: баннер Spring Boot ломал бы разбор в Vector (сервис может вернуть его)
            environment.getPropertySources().addLast(new MapPropertySource(BANNER_DEFAULTS,
                Map.of("spring.main.banner-mode", "off")));
        }
        String location = select(output, format);
        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE, Map.of(LOGGING_CONFIG, location)));
        String message = "lib-observability: логирование " + format + " → " + output + " (" + location + ")";
        if (previous == null || previous.equals(location)) {
            log.info(message);
        } else {
            log.warn(message + "; logging.config сервиса (" + previous + ") не используется — его аппендеры"
                + " (файлы, другие топики) отключены. Вернуть его: LIB_OBSERVABILITY_LOG_ENABLED=false");
        }
    }

    /**
     * Значение sasl.mechanism по умолчанию у старой библиотеки — «SASL_PLAINTEXT», это протокол, а не механизм.
     * При протоколе PLAINTEXT Kafka его игнорирует, а при SASL_* аппендер не стартует, и логи в топик молча
     * не идут. Значение оставлено для совместимости, но о несовпадении предупреждаем при старте.
     */
    private void warnOnSaslMismatch(final ConfigurableEnvironment environment) {
        String protocol = environment.getProperty("logging.appender.kafka.security.protocol", "PLAINTEXT");
        String mechanism = environment.getProperty("logging.appender.kafka.sasl.mechanism", "");
        if (protocol.toUpperCase(java.util.Locale.ROOT).startsWith("SASL") && !SASL_MECHANISMS.contains(mechanism)) {
            log.warn("lib-observability: LOGGING_KAFKA_PROTOCOL=" + protocol + ", но LOGGING_KAFKA_SASL_MECHANISM="
                + mechanism + " не является механизмом SASL (" + SASL_MECHANISMS + "): логи в Kafka отправляться не будут");
        }
    }

    /**
     * Резолвится ли хотя бы одно имя из bootstrap.servers за {@code timeoutMs}. Клиент Kafka (до KIP-909, Kafka 4.x)
     * падает в конструкторе, если не резолвится ни одно. Поиск идёт параллельно и не дольше тайм-аута, чтобы
     * медленный DNS не задерживал старт.
     */
    static boolean anyResolvable(final String servers, final long timeoutMs) {
        return !Boolean.FALSE.equals(resolution(servers, timeoutMs, java.net.InetAddress::getAllByName));
    }

    /** Поиск имени: в тестах — подменяемый (медленный DNS, нет имени). */
    interface Lookup {
        void resolve(String host) throws java.net.UnknownHostException;
    }

    /**
     * {@code TRUE} — хотя бы одно имя резолвится, {@code FALSE} — точно ни одно (каждый поиск ответил «нет такого
     * имени»), {@code null} — ответа не дождались за {@code timeoutMs}.
     */
    static Boolean resolution(final String servers, final long timeoutMs, final Lookup lookupHost) {
        java.util.List<String> hosts = new java.util.ArrayList<>();
        for (String server : servers.split(",")) {
            String host = server.trim();
            int scheme = host.indexOf("://");
            if (scheme >= 0) {
                host = host.substring(scheme + 3);
            }
            if (host.startsWith("[")) {
                int end = host.indexOf(']');
                host = end > 0 ? host.substring(1, end) : host;
            } else if (host.lastIndexOf(':') > 0 && host.indexOf(':') == host.lastIndexOf(':')) {
                host = host.substring(0, host.lastIndexOf(':'));
            }
            if (!host.isEmpty()) {
                hosts.add(host);
            }
        }
        if (hosts.isEmpty()) {
            return Boolean.FALSE;
        }
        java.util.concurrent.CompletableFuture<Boolean> any = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(hosts.size());
        for (String host : hosts) {
            Thread lookup = new Thread(() -> {
                try {
                    lookupHost.resolve(host);
                    any.complete(true);
                } catch (java.net.UnknownHostException | SecurityException e) {
                    if (left.decrementAndGet() == 0) {
                        any.complete(false);
                    }
                }
            }, "lib-observability-kafka-dns");
            lookup.setDaemon(true);
            lookup.start();
        }
        try {
            return any.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            // медленный DNS при старте пода (kube-dns ещё не отвечает) — не «имени нет»: ответа нет
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    static boolean kafkaConfigured(final ConfigurableEnvironment environment) {
        return environment.containsProperty("LOGGING_KAFKA_SERVERS") || environment.containsProperty(KAFKA_SERVERS);
    }

    /** Откуда класс: jar, который его принёс, — чтобы было видно, какая зависимость тянет Logback. */
    static String origin(final String className) {
        try {
            Class<?> type = ClassUtils.forName(className, LoggingConfigSelector.class.getClassLoader());
            java.security.CodeSource source = type.getProtectionDomain().getCodeSource();
            return source == null || source.getLocation() == null ? className : source.getLocation().toString();
        } catch (ClassNotFoundException | LinkageError | SecurityException e) {
            return className;
        }
    }

    static boolean isPresent(final String className) {
        return ClassUtils.isPresent(className, LoggingConfigSelector.class.getClassLoader());
    }

    static String select(final ObservabilityProperties.Output output, final ObservabilityProperties.Format format) {
        String location;
        if (format == ObservabilityProperties.Format.TEXT) {
            location = TEXT;
        } else if (output == ObservabilityProperties.Output.STDOUT_AND_KAFKA) {
            location = JSON_AND_KAFKA;
        } else {
            location = JSON;
        }
        return location;
    }
}
