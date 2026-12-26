package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderWire;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** LangChain4j adapter over the shared governed outbound transport. */
public final class BoundedLangChain4jHttpClientBuilder implements HttpClientBuilder {
    private final int maximumResponseBytes;
    private final ProviderEndpointValidator endpointValidator;
    private final long inputAllowance;
    private final boolean preflight;
    private final ModelProviderException.HttpAttempts attempts;
    private final ModelProviderWire wire;
    private Duration connectTimeout = Duration.ofSeconds(10);
    private Duration readTimeout;

    public BoundedLangChain4jHttpClientBuilder(int maximumResponseBytes, ProviderEndpointValidator endpointValidator) {
        this(maximumResponseBytes, endpointValidator, Long.MAX_VALUE, false, new ModelProviderException.HttpAttempts());
    }

    BoundedLangChain4jHttpClientBuilder(
            int maximumResponseBytes, ProviderEndpointValidator endpointValidator,
            long inputAllowance, boolean preflight, ModelProviderException.HttpAttempts attempts) {
        this(maximumResponseBytes, endpointValidator, inputAllowance, preflight, attempts, null);
    }

    BoundedLangChain4jHttpClientBuilder(
            int maximumResponseBytes, ProviderEndpointValidator endpointValidator,
            long inputAllowance, boolean preflight, ModelProviderException.HttpAttempts attempts, ModelProviderWire wire) {
        this.wire = wire;
        this.inputAllowance = inputAllowance;
        this.attempts = attempts;
        this.preflight = preflight;
        this.maximumResponseBytes = maximumResponseBytes;
        this.endpointValidator = java.util.Objects.requireNonNull(endpointValidator, "endpointValidator");
    }

    @Override
    public Duration connectTimeout() { return connectTimeout; }
    @Override
    public HttpClientBuilder connectTimeout(Duration timeout) {
        connectTimeout = timeout;
        return this;
    }
    @Override
    public Duration readTimeout() { return readTimeout; }
    @Override
    public HttpClientBuilder readTimeout(Duration timeout) {
        readTimeout = timeout;
        return this;
    }

    @Override
    public HttpClient build() {
        return new HttpClient() {
            @Override
            public SuccessfulHttpResponse execute(HttpRequest request) {
                var builder = java.net.http.HttpRequest.newBuilder(URI.create(request.url()))
                        .timeout(readTimeout == null ? Duration.ofSeconds(60) : readTimeout);
                request.headers().forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
                byte[] payload = request.body() == null ? null : request.body().getBytes(StandardCharsets.UTF_8);
                ProviderContextBudget.check(payload, inputAllowance);
                if (preflight) {
                    if (wire != null) {
                        GovernedHttpTransport.checkBudget(
                                payload, URI.create(request.url()).getPath().endsWith("/responses"), wire.terms());
                    }
                    // Stop before all transport work. No fake model response is parsed or persisted.
                    throw new PreflightComplete();
                }
                builder.method(request.method().name(), java.net.http.HttpRequest.BodyPublishers.noBody());
                try {
                    attempts.started();
                    var response = GovernedHttpTransport.send(builder.build(), payload,
                            javax.net.ssl.SSLContext.getDefault(), connectTimeout, endpointValidator, maximumResponseBytes, wire);
                    byte[] bytes;
                    try (var stream = response.body()) { bytes = stream.readAllBytes(); }
                    if (bytes.length > maximumResponseBytes) { throw new ResponseTooLargeException(); }
                    attempts.completed(response.statusCode());
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new HttpException(response.statusCode(), new String(bytes, StandardCharsets.UTF_8));
                    }
                    return SuccessfulHttpResponse.builder().statusCode(response.statusCode())
                            .headers(response.headers().map()).body(bytes).build();
                } catch (java.net.http.HttpTimeoutException exception) {
                    throw new TimeoutException(exception);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(exception);
                } catch (GovernedHttpTransport.ResponseTooLargeException exception) {
                    throw new ResponseTooLargeException();
                } catch (IOException exception) {
                    throw new dev.langchain4j.exception.RetriableException("Model Provider transport is unavailable", exception);
                } catch (java.security.NoSuchAlgorithmException exception) {
                    throw new IllegalStateException("TLS is unavailable", exception);
                }
            }

            @Override
            public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
                listener.onError(new UnsupportedOperationException("Streaming is not enabled for workflow Agent model calls"));
            }
        };
    }

    static final class PreflightComplete extends RuntimeException {
        private PreflightComplete() {
            super(null, null, false, false);
        }
    }

    static final class ResponseTooLargeException extends RuntimeException {
        private ResponseTooLargeException() { super("Model Provider response exceeded the configured size limit"); }
    }
}
