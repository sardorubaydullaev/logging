package uz.b2c.kapitalbank.commons.observability.log4j;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;

/** Служебные сообщения log4j — JSON-строка без пароля Kafka (ревью 2026-11-27, F2). */
class MaskingStatusListenerTest {

    @Test
    void kafkaAppenderErrorIsJsonAndHasNoPassword() throws Exception {
        String line = MaskingStatusListener.format(Instant.parse("2026-11-27T10:00:00Z"), Level.ERROR,
            "Unable to write to Kafka in appender [Kafka]: KafkaManager{sasl.jaas.config=org.apache.kafka.common.security"
                + ".scram.ScramLoginModule required username=\"svc\" password=\"TopSecretPwd42\";, card 8600123456781233}\n\tat x");
        assertThat(line).doesNotContain("TopSecretPwd42").doesNotContain("8600123456781233").doesNotContain("\n");
        var json = new ObjectMapper().readTree(line);
        assertThat(json.get("level").asText()).isEqualTo("ERROR");
        assertThat(json.get("otel.scope.name").asText()).isEqualTo("org.apache.logging.log4j.status");
        assertThat(json.get("message").asText()).contains("Unable to write to Kafka");
    }
}
