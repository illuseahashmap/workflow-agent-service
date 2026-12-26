package io.github.illuseahashmap.agent.provider.application.port;

import io.github.illuseahashmap.agent.provider.domain.AgentProviderType;

public interface ModelProviderPort {

    /** Only HTTP implementations that can bind the final serialized bytes may opt in. */
    interface Http extends ModelProviderPort {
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
