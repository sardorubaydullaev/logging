package uz.b2c.kapitalbank.commons.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;
import uz.b2c.kapitalbank.commons.observability.masker.JsonBodyMasker;
import uz.b2c.kapitalbank.commons.observability.masker.LogTextMasker;
import uz.b2c.kapitalbank.commons.observability.masker.XmlBodyMasker;

/**
 * Свойство PCI DSS для текстового маскера: какой бы текст ни окружал номер карты — дата, сумма, время, телефон,
 * другие числа — и какими бы разделителями ни были разбиты группы цифр, из номера в логе видно не больше первых 6
 * и последних 4 цифр. Проверяется на случайных номерах с верной контрольной суммой, а не на примерах: ревью rc5
 * нашло обходы, которых не было в корпусе примеров.
 * <p>
 * Маскирование сохраняет позиции цифр (цифра заменяется на «*», разделители остаются), поэтому номер в выводе
 * находится по числу цифр перед ним во входе, и проверяется каждая средняя цифра номера.
 */
class PanMaskingPropertyTest {

    private static final String[] SEPARATORS = {" ", "\u00A0", "\u00C2\u00A0", "\u202F", "\u2007", "\t", "-", ".", "/", "_", ",", "  ", " - "};
    private static final String[] PREFIXES = {"", "Перевод ", "Перевод 102.00 ", "27.11.2026 ", "23:51 ", "сумма 1 250 000,50 ",
        "+998 90 123 45 67 ", "998901234567 ", "1 2 3 4 5 6 ", "id 42 ", "card ", "N", "(", "[", "{\"note\":\"", "ref_"};
    private static final String[] SUFFIXES = {"", " ", " 100", " UZS", " 27.11.2026", ".", ",", " 1 2 3", " 2024", ")", "\"}"};
    private static final String[] BINS = {"8600", "9860", "5614", "4111", "5555", "6262", "4278"};

    @Test
    void textNeverRevealsMiddleDigitsOfACard() {
        Random random = new Random(20261127);
        MaskingRules rules = MaskingRules.base();
        for (int round = 0; round < 60_000; round++) {
            String pan = randomPan(random);
            String prefix = PREFIXES[random.nextInt(PREFIXES.length)];
            String text = prefix + grouped(pan, random) + SUFFIXES[random.nextInt(SUFFIXES.length)];
            assertMiddleHidden(text, LogTextMasker.mask(text, rules), pan, digitsIn(prefix));
        }
    }

    @Test
    void jsonStringValuesNeverRevealMiddleDigitsOfACard() throws Exception {
        Random random = new Random(7);
        MaskingRules rules = MaskingRules.base();
        ObjectMapper mapper = new ObjectMapper();
        JsonBodyMasker masker = new JsonBodyMasker(rules);
        for (int round = 0; round < 20_000; round++) {
            String pan = randomPan(random);
            String prefix = PREFIXES[random.nextInt(9)];
            String note = prefix + grouped(pan, random) + SUFFIXES[random.nextInt(7)];
            byte[] body = mapper.writeValueAsBytes(java.util.Map.of("note", note));
            String masked = mapper.readTree(masker.mask(body, body.length, false)).get("note").asText();
            assertMiddleHidden(note, masked, pan, digitsIn(prefix));
        }
    }

    @Test
    void xmlTextNeverRevealsMiddleDigitsOfACard() {
        Random random = new Random(11);
        MaskingRules rules = MaskingRules.base();
        XmlBodyMasker masker = new XmlBodyMasker(rules);
        for (int round = 0; round < 10_000; round++) {
            String pan = randomPan(random);
            String prefix = PREFIXES[random.nextInt(9)];
            String note = prefix + grouped(pan, random).replace("\u00A0", " ").replace("\u202F", " ").replace("\u2007", " ");
            String xml = "<r><note>" + note + "</note></r>";
            byte[] body = xml.getBytes(StandardCharsets.UTF_8);
            String masked = masker.mask(body, body.length, false);
            String value = masked.substring(masked.indexOf("<note>") + 6, masked.indexOf("</note>"));
            assertMiddleHidden(note, value, pan, digitsIn(prefix));
        }
    }

    private static void assertMiddleHidden(final String input, final String output, final String pan, final int offset) {
        String projected = project(output);
        assertThat(projected.length()).as("позиции цифр сохраняются: «%s» → «%s»", input, output)
            .isEqualTo(digitsIn(input));
        for (int k = 6; k < pan.length() - 4; k++) {
            assertThat(projected.charAt(offset + k)).as("цифра %d номера %s видна: «%s» → «%s»", k + 1, pan, input, output)
                .isEqualTo('*');
        }
    }

    /** Цифры и «*» вывода — позиции совпадают с цифрами входа. */
    private static String project(final String text) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '0' && c <= '9') || c == '*') {
                result.append(c);
            }
        }
        return result.toString();
    }

    private static int digitsIn(final String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) >= '0' && text.charAt(i) <= '9') {
                count++;
            }
        }
        return count;
    }

    /** Номер по группам из 4 цифр через случайные разделители, иногда слитно. */
    private static String grouped(final String pan, final Random random) {
        if (random.nextInt(5) == 0) {
            return pan;
        }
        String separator = SEPARATORS[random.nextInt(SEPARATORS.length)];
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < pan.length(); i += 4) {
            if (i > 0) {
                result.append(random.nextInt(4) == 0 ? SEPARATORS[random.nextInt(SEPARATORS.length)] : separator);
            }
            result.append(pan, i, Math.min(pan.length(), i + 4));
        }
        return result.toString();
    }

    private static String randomPan(final Random random) {
        StringBuilder pan = new StringBuilder(BINS[random.nextInt(BINS.length)]);
        int length = random.nextInt(4) == 0 ? 19 : 16;
        while (pan.length() < length - 1) {
            pan.append(random.nextInt(10));
        }
        for (int check = 0; check < 10; check++) {
            String candidate = pan.toString() + check;
            if (luhn(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException();
    }

    private static boolean luhn(final String digits) {
        int sum = 0;
        boolean doubleIt = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (doubleIt) {
                d = d * 2 > 9 ? d * 2 - 9 : d * 2;
            }
            sum += d;
            doubleIt = !doubleIt;
        }
        return sum % 10 == 0;
    }
    @Test
    void cardSplitByMarkupNeverRevealsMiddleDigits() {
        Random random = new Random(13);
        XmlBodyMasker masker = new XmlBodyMasker(MaskingRules.base());
        for (int round = 0; round < 10_000; round++) {
            String pan = randomPan(random);
            String prefix = random.nextBoolean() ? "102 00 " : random.nextBoolean() ? "27.11.2026 " : "";
            StringBuilder xml = new StringBuilder("<r><n>").append(prefix);
            boolean wrap = random.nextBoolean();
            for (int i = 0; i < pan.length(); i += 4) {
                String group = pan.substring(i, Math.min(pan.length(), i + 4));
                xml.append(wrap ? "<i>" + group + "</i>" : (i == 0 ? "" : "<b/>") + group);
            }
            xml.append("</n></r>");
            byte[] body = xml.toString().getBytes(StandardCharsets.UTF_8);
            String masked = masker.mask(body, body.length, false);
            assertMiddleHidden(xml.toString(), masked, pan, digitsIn(prefix));
        }
    }
}
