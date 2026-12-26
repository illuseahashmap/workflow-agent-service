package io.github.illuseahashmap.agent.provider.application.port;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** One synchronous physical send. No prompts, credentials, headers or raw replies reach the ledger. */
public final class ModelProviderWire {
    private final Function<String, UUID> bind;
    private final AtomicBoolean attempted = new AtomicBoolean();
    private UUID clientRequestId;
    private Usage usage;

    public ModelProviderWire(Function<String, UUID> bind) {
        this.bind = Objects.requireNonNull(bind);
    }

    public UUID bind(String bodySha256) {
        if (!attempted.compareAndSet(false, true)) {
            throw new IllegalStateException("A model permit allows only one HTTP request");
        }
        clientRequestId = Objects.requireNonNull(bind.apply(bodySha256));
        return clientRequestId;
    }

    public boolean bound() {
        return clientRequestId != null;
    }

    /** Null means unknown. An explicit pair of zero counts is a distinct observation. */
    public Usage usage() {
        return usage;
    }

    public void observeUsage(int inputTokens, int outputTokens) {
        if (!bound() || usage != null || inputTokens < 0 || outputTokens < 0) {
            throw new IllegalStateException("Invalid physical usage observation");
        }
        usage = new Usage(inputTokens, outputTokens);
    }

    public record Usage(int inputTokens, int outputTokens) {}
}
