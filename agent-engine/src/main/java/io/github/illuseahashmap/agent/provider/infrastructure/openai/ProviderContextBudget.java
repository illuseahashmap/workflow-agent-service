package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderFailureKind;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Uses encoded UTF-8 request bytes as a conservative input estimate, not provider token usage. */
@Component
record ProviderContextBudget(
        @Value("${workflow.agent.provider.openai.context-tokens:0}") int contextTokens,
        @Value("${workflow.agent.provider.openai.default-output-tokens:4096}") int defaultOutputTokens,
        @Value("${workflow.agent.provider.openai.safety-tokens:2048}") int safetyTokens) {

    static final ProviderContextBudget REQUEST_ONLY = new ProviderContextBudget(0, 4096, 2048);

    ProviderContextBudget {
        if (contextTokens < 0
                || defaultOutputTokens < 1
                || safetyTokens < 1
                || (contextTokens > 0 && (long) defaultOutputTokens + safetyTokens >= contextTokens)) {
            throw new IllegalArgumentException("Invalid OpenAI provider context or token reserves");
        }
    }

    java.util.OptionalInt defaultOutputLimit() {
        return contextTokens > 0
                ? java.util.OptionalInt.of(defaultOutputTokens) : java.util.OptionalInt.empty();
    }

    ModelProviderRequest withDefaults(ModelProviderRequest request) {
        if (contextTokens > 0 && request.maximumOutputTokens() == null) {
            return request.withMaximumOutputTokens(defaultOutputTokens);
        }
        return request;
    }

    long inputAllowance(ModelProviderRequest request) {
        var window = request.contextWindow();
        int outputTokens = request.maximumOutputTokens() == null ? defaultOutputTokens : request.maximumOutputTokens();
        long allowance = Long.MAX_VALUE;
        if (window != null) {
            allowance = (long) window.contextTokens() - window.safetyTokens() - outputTokens;
        }
        if (contextTokens > 0) {
            long global = (long) contextTokens - safetyTokens - outputTokens;
            allowance = Math.min(allowance, global);
        }
        return allowance;
    }

    static void check(byte[] payload, long inputAllowance) {
        if (inputAllowance != Long.MAX_VALUE && (payload == null || payload.length > inputAllowance)) {
            throw new ModelProviderException(
                    "PROVIDER_CONTEXT_LIMIT_EXCEEDED",
                    ModelProviderFailureKind.PERMANENT,
                    "Model request exceeds the configured input budget",
                    "模型请求超过单次上下文预算，请减少输入、工具定义或历史内容，或核对模型窗口及预留额度");
        }
    }
}
