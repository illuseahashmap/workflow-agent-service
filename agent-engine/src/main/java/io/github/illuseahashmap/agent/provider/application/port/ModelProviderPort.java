package io.github.illuseahashmap.agent.provider.application.port;

import io.github.illuseahashmap.agent.provider.domain.AgentProviderType;

public interface ModelProviderPort {

    /** Only HTTP implementations that can bind the final serialized bytes may opt in. */
    interface Http extends ModelProviderPort {
        /** Implicit per-call output cap, only used if a request has no explicit maximum. */
        default java.util.OptionalInt defaultOutputLimit() {
            return java.util.OptionalInt.empty();
        }

        /** Validate the actual serializer output without reserving or sending a physical call. */
        default void preflightBudgeted(ModelProviderRequest request, ModelProviderWire.Terms terms) {
            throw new IllegalStateException("Adapter cannot verify model budget constraints");
        }

        ModelProviderResponse invokeBound(ModelProviderRequest request, ModelProviderWire wire);
    }

    AgentProviderType providerType();

    /** Provider-specific capabilities; runtimes must not infer them from credentials. */
    default ModelProviderCapabilities capabilities(String baseUrl) {
        return ModelProviderCapabilities.textFallback("unknown");
    }

    /** Compatibility facade for callers that only need native tool calling. */
    default boolean supportsNativeToolCalling(String baseUrl) {
        return capabilities(baseUrl).nativeToolCalling();
    }

    /** Local validation before reserving a physical call. Implementations must never send a request. */
    default void preflight(ModelProviderRequest request) {}

    ModelProviderResponse invoke(ModelProviderRequest request);
}
