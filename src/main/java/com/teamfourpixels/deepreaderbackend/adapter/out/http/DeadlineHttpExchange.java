package com.teamfourpixels.deepreaderbackend.adapter.out.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class DeadlineHttpExchange {
    private final long started = System.nanoTime();
    private final long budget;

    public DeadlineHttpExchange(Duration deadline) { budget = deadline.toNanos(); }

    public long deadlineNanos() { return started + budget; }

    public boolean expired() { return System.nanoTime() - started >= budget; }

    public Duration remaining() throws TimeoutException {
        long remaining = budget - (System.nanoTime() - started);
        if (remaining <= 0) throw new TimeoutException();
        return Duration.ofNanos(remaining);
    }

    public HttpResponse<byte[]> send(HttpClient client, HttpRequest request, int maxBytes)
            throws IOException, InterruptedException, TimeoutException {
        remaining();
        var future = client.sendAsync(request, info -> info.statusCode() == 200 ? new BoundedBody(maxBytes) : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = future.get(remaining().toNanos(), TimeUnit.NANOSECONDS);
            remaining();
            return response;
        } catch (ExecutionException ex) {
            future.cancel(true);
            if (ex.getCause() instanceof IOException io) throw io;
            throw new IOException("HTTP exchange failed");
        } catch (InterruptedException | TimeoutException ex) {
            future.cancel(true);
            throw ex;
        }
    }

    public static final class BodyLimitException extends IOException {
        public BodyLimitException() { super("Provider response exceeds limit"); }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private BoundedBody(int limit) { this.limit = limit; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new BodyLimitException());
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable throwable) { result.completeExceptionally(throwable); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
