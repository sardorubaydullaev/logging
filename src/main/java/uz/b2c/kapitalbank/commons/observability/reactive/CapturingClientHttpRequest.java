package uz.b2c.kapitalbank.commons.observability.reactive;

import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.http.client.reactive.ClientHttpRequestDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import uz.b2c.kapitalbank.commons.observability.BodyCapture;

/**
 * Исходящий запрос WebClient, который отдаёт первые байты тела в захват для лога по мере отправки.
 * Тело не буферизуется: оно уходит внешней системе тем же потоком буферов.
 */
public final class CapturingClientHttpRequest extends ClientHttpRequestDecorator {

    private final BodyCapture capture;

    public CapturingClientHttpRequest(final ClientHttpRequest delegate, final BodyCapture capture) {
        super(delegate);
        this.capture = capture;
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
