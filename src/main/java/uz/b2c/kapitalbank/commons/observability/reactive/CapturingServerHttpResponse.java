package uz.b2c.kapitalbank.commons.observability.reactive;

import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.BodyCapture;

/**
 * Ответ, который уходит клиенту сразу и попутно отдаёт первые байты в захват для лога. Так в запись попадает и
 * тело, которое написал сам сервис, и тело, которое gateway проксировал от внешней системы.
 */
public final class CapturingServerHttpResponse extends ServerHttpResponseDecorator {

    private final BodyCapture capture;

    public CapturingServerHttpResponse(final ServerHttpResponse delegate, final int limit) {
        super(delegate);
        this.capture = new BodyCapture(limit);
    }

    public BodyCapture capture() {
        return capture;
    }

    /** Content-Length, который объявило приложение, или -1: размер тела по сети для http.response.body.size. */
    public long declaredLength() {
        return getHeaders().getContentLength();
    }

    @Override
    public Mono<Void> writeWith(final Publisher<? extends DataBuffer> body) {
        return super.writeWith(Flux.from(body).doOnNext(buffer -> DataBuffers.capture(capture, buffer)));
    }

    @Override
    public Mono<Void> writeAndFlushWith(final Publisher<? extends Publisher<? extends DataBuffer>> body) {
        return super.writeAndFlushWith(Flux.from(body)
            .map(part -> Flux.from(part).doOnNext(buffer -> DataBuffers.capture(capture, buffer))));
    }
}
