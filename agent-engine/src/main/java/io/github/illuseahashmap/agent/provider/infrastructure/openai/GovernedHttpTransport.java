package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderFailureKind;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderWire;
import io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.util.Timeout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Common wire boundary: validated connection DNS, normal TLS identity, no redirects, bounded I/O.
 */
public final class GovernedHttpTransport {
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();
    private static final String CLIENT_REQUEST_ID = "X-Client-Request-Id";
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private GovernedHttpTransport() {}

    private static ScheduledThreadPoolExecutor deadlines() {
        var pool =
                new ScheduledThreadPoolExecutor(
                        1,
                        task -> {
                            var thread = new Thread(task, "outbound-http-deadline");
                            thread.setDaemon(true);
                            return thread;
                        });
        pool.setRemoveOnCancelPolicy(true);
        return pool;
    }

    public static HttpResponse<InputStream> send(
            HttpRequest request,
            byte[] payload,
            HttpClient configuration,
            ProviderEndpointValidator policy,
            int maximumBytes)
            throws IOException, InterruptedException {
        return send(request, payload, configuration, policy, maximumBytes, null);
    }

    static HttpResponse<InputStream> send(
            HttpRequest request, byte[] payload, HttpClient configuration,
            ProviderEndpointValidator policy, int maximumBytes, ModelProviderWire wire)
            throws IOException, InterruptedException {
        return send(request, payload, configuration.sslContext(),
                configuration.connectTimeout().orElse(Duration.ofSeconds(10)), policy, maximumBytes, wire);
    }

    public static HttpResponse<InputStream> send(
            HttpRequest request,
            byte[] payload,
            javax.net.ssl.SSLContext sslContext,
            Duration connectTimeout,
            ProviderEndpointValidator policy,
            int maximumBytes)
            throws IOException, InterruptedException {
        return send(request, payload, sslContext, connectTimeout, policy, maximumBytes, null);
    }

    static HttpResponse<InputStream> send(
            HttpRequest request, byte[] payload, javax.net.ssl.SSLContext sslContext, Duration connectTimeout,
            ProviderEndpointValidator policy, int maximumBytes, ModelProviderWire wire)
            throws IOException, InterruptedException {
        long started = System.nanoTime();
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Outbound call interrupted");
        }
        policy.validate(request.uri());
        var expired = new AtomicBoolean();
        var manager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(
                                new org.apache.hc.client5.http.DnsResolver() {
                                    public java.net.InetAddress[] resolve(String host)
                                            throws java.net.UnknownHostException {
                                        return policy.resolve(host);
                                    }

                                    public String resolveCanonicalHostname(String host) {
                                        return host;
                                    }
                                })
                        .setTlsSocketStrategy(
                                ClientTlsStrategyBuilder.create()
                                        .setSslContext(sslContext)
                                        .buildClassic())
                        .setDefaultConnectionConfig(
                                ConnectionConfig.custom()
                                        .setConnectTimeout(
                                                Timeout.ofMilliseconds(connectTimeout.toMillis()))
                                        .build())
                        .build();
        try (var client =
                HttpClients.custom()
                        .setConnectionManager(manager)
                        .disableAutomaticRetries()
                        .disableRedirectHandling()
                        .disableCookieManagement()
                        .build()) {
            var outbound =
                    new org.apache.hc.client5.http.classic.methods.HttpUriRequestBase(
                            request.method(), request.uri());
            request.headers()
                    .map()
                    .forEach(
                            (name, values) ->
                                    values.forEach(value -> outbound.addHeader(name, value)));
            if (payload != null) {
                outbound.setEntity(
                        new org.apache.hc.core5.http.io.entity.ByteArrayEntity(
                                payload, org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
            }
            var configured = request.timeout().orElse(Duration.ofSeconds(60));
            if (wire != null) {
                // These are the final bytes of the Apache entity, not a re-serialization of the intent.
                if (payload == null || !"POST".equals(request.method()) || outbound.containsHeader(CLIENT_REQUEST_ID)) {
                    throw new IllegalStateException("Invalid request for governed model dispatch");
                }
                checkBudget(payload, request.uri().getPath().endsWith("/responses"), wire.terms());
                var requestId = wire.bind(sha256(payload));
                outbound.setHeader(CLIENT_REQUEST_ID, requestId.toString());
                configured = configured.minusNanos(System.nanoTime() - started);
                if (configured.isZero() || configured.isNegative()) {
                    throw new java.net.http.HttpTimeoutException("Model dispatch registration exceeded deadline");
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Model dispatch interrupted");
                }
            }
            var scoped = ExecutionDeadline.remainingOrNull();
            long timeout =
                    Math.max(
                            1,
                            (scoped == null
                                            ? configured
                                            : ExecutionDeadline.minimum(configured, scoped))
                                    .toMillis());
            outbound.setConfig(
                    RequestConfig.custom()
                            .setAuthenticationEnabled(wire == null)
                            .setResponseTimeout(Timeout.ofMilliseconds(timeout))
                            .build());
            var deadline =
                    DEADLINES.schedule(
                            () -> {
                                expired.set(true);
                                outbound.cancel();
                            },
                            timeout,
                            TimeUnit.MILLISECONDS);
            try {
                return client.execute(
                        outbound,
                        response -> {
                            byte[] bytes;
                            try (var stream =
                                    response.getEntity() == null
                                            ? InputStream.nullInputStream()
                                            : response.getEntity().getContent()) {
                                bytes = stream.readNBytes(Math.addExact(maximumBytes, 1));
                                if (bytes.length > maximumBytes) {
                                    outbound.cancel();
                                    throw new ResponseTooLargeException();
                                }
                            }
                            if (wire != null && response.getCode() >= 200 && response.getCode() < 300) {
                                observeUsage(wire, request.uri().getPath().endsWith("/responses"), bytes);
                            }
                            var headers = new HashMap<String, List<String>>();
                            for (var header : response.getHeaders()) {
                                headers.computeIfAbsent(
                                                header.getName(), ignored -> new ArrayList<>())
                                        .add(header.getValue());
                            }
                            return new Response(
                                    response.getCode(),
                                    HttpHeaders.of(headers, (name, value) -> true),
                                    new ByteArrayInputStream(bytes),
                                    request);
                        });
            } finally {
                deadline.cancel(false);
            }
        } catch (IOException exception) {
            if (expired.get() || exception instanceof java.net.SocketTimeoutException) {
                throw new java.net.http.HttpTimeoutException("Outbound request deadline exceeded");
            }
            throw exception;
        }
    }

    private static String sha256(byte[] payload) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    /** Both the local serializer probe and the final transport must enforce the very same reservation. */
    static void checkBudget(byte[] payload, boolean responsesApi, ModelProviderWire.Terms terms) {
        if (terms == null) {
            return;
        }
        try {
            var body = payload == null ? null : STRICT_JSON.readTree(payload);
            if (body != null && body.isObject() && terms.model().equals(body.path("model").textValue())) {
                // Each supported serializer has one cap. Conflicting aliases are unsafe even if equal.
                boolean singular = responsesApi
                        ? !body.has("max_tokens") && !body.has("max_completion_tokens")
                        : !body.has("max_output_tokens") && body.has("max_tokens") != body.has("max_completion_tokens");
                var limit = body.path(responsesApi ? "max_output_tokens"
                        : body.has("max_tokens") ? "max_tokens" : "max_completion_tokens");
                var choices = body.path("n");
                if (singular && count(limit) && limit.intValue() == terms.outputLimit()
                        && (choices.isMissingNode() || count(choices) && choices.intValue() == 1)) {
                    return;
                }
            }
        } catch (IOException invalid) {
            // Avoid including the provider payload in the failure or stack trace.
        }
        throw new ModelProviderException("PROVIDER_REQUEST_INVALID", ModelProviderFailureKind.PERMANENT,
                "Model request does not match the reserved model and output limit");
    }

    // SDKs may silently default omitted usage to zero. Only a complete raw pair is accounting proof.
    private static void observeUsage(ModelProviderWire wire, boolean responsesApi, byte[] body) {
        try {
            var root = STRICT_JSON.readTree(body);
            if (root == null) {
                return;
            }
            var usage = root.path("usage");
            var input = usage.path(responsesApi ? "input_tokens" : "prompt_tokens");
            var output = usage.path(responsesApi ? "output_tokens" : "completion_tokens");
            var total = usage.path("total_tokens");
            if (count(input) && count(output)
                    && (total.isMissingNode() || total.isIntegralNumber() && total.canConvertToLong()
                        && total.longValue() == input.longValue() + output.longValue())) {
                wire.observeUsage(input.intValue(), output.intValue());
            }
        } catch (IOException invalid) {
            // The adapter still validates the business response. Usage stays unknown.
        }
    }

    private static boolean count(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }

    private record Response(
            int statusCode, HttpHeaders headers, InputStream body, HttpRequest request)
            implements HttpResponse<InputStream> {
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return Optional.empty();
        }

        public Optional<javax.net.ssl.SSLSession> sslSession() {
            return Optional.empty();
        }

        public java.net.URI uri() {
            return request.uri();
        }

        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    public static final class ResponseTooLargeException extends IOException {
        public ResponseTooLargeException() {
            super("Outbound response exceeds the configured size limit");
        }
    }
}
