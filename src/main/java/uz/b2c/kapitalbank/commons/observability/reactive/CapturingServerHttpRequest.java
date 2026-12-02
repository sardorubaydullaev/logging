package uz.b2c.kapitalbank.commons.observability.reactive;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import reactor.core.publisher.Flux;
import uz.b2c.kapitalbank.commons.observability.BodyCapture;

/**
 * Запрос, который копит первые байты тела по мере чтения приложением (или проксирования в gateway).
 * Тело целиком не буферизуется: через gateway проходят файлы в десятки мегабайт.
 */
public final class CapturingServerHttpRequest extends ServerHttpRequestDecorator {

    private final BodyCapture capture;

    public CapturingServerHttpRequest(final ServerHttpRequest delegate, final int limit) {
        super(delegate);
        this.capture = new BodyCapture(limit);
    }

    public BodyCapture capture() {
        return capture;
    }

    @Override
    public Flux<DataBuffer> getBody() {
        return super.getBody().doOnNext(buffer -> DataBuffers.capture(capture, buffer));
    }
}
