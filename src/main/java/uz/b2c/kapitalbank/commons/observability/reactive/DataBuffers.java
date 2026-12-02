package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.core.io.buffer.DataBuffer;
import uz.b2c.kapitalbank.commons.observability.BodyCapture;

import java.nio.ByteBuffer;

/**
 * Копирование начала реактивного тела в захват для лога.
 * <p>
 * Буфер проходит мимо: он уходит дальше по цепочке тому, кто его ждёт (приложению или клиенту), поэтому читать его
 * разрушающе нельзя и держать ссылку на него тоже — байты копируются сразу, не меняя позицию чтения буфера.
 */
public final class DataBuffers {

    private DataBuffers() {
    }

    public static void capture(final BodyCapture capture, final DataBuffer buffer) {
        if (capture == null || buffer == null || buffer.readableByteCount() == 0) {
            return;
        }
        try (DataBuffer.ByteBufferIterator readable = buffer.readableByteBuffers()) {
            while (readable.hasNext()) {
                ByteBuffer slice = readable.next();
                capture.write(slice);
            }
        }
    }
}
