package vip.mate.observability;

import io.opentelemetry.common.ComponentLoader;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.HttpResponse;
import io.opentelemetry.sdk.common.export.HttpSender;
import io.opentelemetry.sdk.common.export.HttpSenderConfig;
import io.opentelemetry.sdk.common.export.HttpSenderProvider;
import io.opentelemetry.sdk.common.export.MessageWriter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/** Some self-hosted Langfuse servers close connections on an h2c upgrade request. */
final class LangfuseHttpSender implements HttpSender {
    // Override only this exporter's transport. Keep OTLP serialization and instrumentation in the SDK.
    static final ComponentLoader LOADER = new ComponentLoader() {
        private final ComponentLoader defaults = ComponentLoader.forClassLoader(LangfuseHttpSender.class.getClassLoader());

        @Override
        public <T> Iterable<T> load(Class<T> spi) {
            if (spi == HttpSenderProvider.class) {
                HttpSenderProvider provider = LangfuseHttpSender::new;
                return List.of(spi.cast(provider));
            }
            return defaults.load(spi);
        }
    };

    private final HttpSenderConfig config;
    private final HttpClient client;

    private LangfuseHttpSender(HttpSenderConfig config) {
        this.config = config;
        this.client = newClient(config.getConnectTimeout());
    }

    static HttpClient newClient(Duration connectTimeout) {
        return HttpClient.newBuilder().connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public void send(MessageWriter writer, Consumer<HttpResponse> onResponse, Consumer<Throwable> onError) {
        // The SDK may reuse the writer once send returns.
        var bytes = new ByteArrayOutputStream(Math.max(0, writer.getContentLength()));
        try {
            writer.writeMessage(bytes);
        } catch (IOException e) {
            onError.accept(e);
            return;
        }
        var body = HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray());
        Thread.startVirtualThread(() -> {
            int status;
            try {
                status = post(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                onError.accept(e);
                return;
            } catch (IOException | RuntimeException e) {
                onError.accept(e);
                return;
            }
            onResponse.accept(new Status(status));
        });
    }

    private int post(HttpRequest.BodyPublisher body) throws IOException, InterruptedException {
        var retry = config.getRetryPolicy();
        var timeout = config.getTimeout();
        var delay = retry == null ? Duration.ZERO : retry.getInitialBackoff();
        long deadline = System.nanoTime() + timeout.toNanos();
        for (int attempt = 1; ; attempt++) {
            var request = HttpRequest.newBuilder(config.getEndpoint()).timeout(timeout)
                    .header("Content-Type", config.getContentType()).POST(body);
            config.getHeadersSupplier().get().forEach((key, values) ->
                    values.forEach(value -> request.header(key, value)));
            boolean canRetry = retry != null && attempt < retry.getMaxAttempts() && !client.isTerminated();
            try {
                int code = client.send(request.build(), BodyHandlers.discarding()).statusCode();
                if (!canRetry || (code != 429 && code != 502 && code != 503 && code != 504)
                        || deadline - System.nanoTime() <= delay.toNanos()) return code;
            } catch (IOException e) {
                if (!canRetry || deadline - System.nanoTime() <= delay.toNanos()) throw e;
            }
            Thread.sleep(delay);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Langfuse export timed out");
            timeout = Duration.ofNanos(remaining);
            delay = Duration.ofNanos(Math.min(retry.getMaxBackoff().toNanos(),
                    (long) (delay.toNanos() * retry.getBackoffMultiplier())));
        }
    }

    @Override
    public CompletableResultCode shutdown() {
        client.shutdown();
        return CompletableResultCode.ofSuccess();
    }

    // Discard the remote body rather than logging potentially sensitive diagnostics.
    private record Status(int code) implements HttpResponse {
        @Override public int getStatusCode() { return code; }
        @Override public String getStatusMessage() { return "HTTP " + code; }
        @Override public byte[] getResponseBody() { return new byte[0]; }
    }
}
