package io.github.illuseahashmap.agent.provider.application.port;

public final class ModelProviderException extends RuntimeException {

    private final String errorCode;
    private final ModelProviderFailureKind failureKind;
    private final String safeDetail;
    private final boolean confirmedRejection;

    public ModelProviderException(
            String errorCode,
            ModelProviderFailureKind failureKind,
            String message
    ) {
        super(message);
        this.errorCode = errorCode;
        this.failureKind = failureKind;
        this.safeDetail = null;
        this.confirmedRejection = false;
    }

    public ModelProviderException(
            String errorCode,
            ModelProviderFailureKind failureKind,
            String message,
            Throwable cause
    ) {
        super(message, cause);
        this.errorCode = errorCode;
        this.failureKind = failureKind;
        this.safeDetail = null;
        this.confirmedRejection = false;
    }

    public ModelProviderException(
            String errorCode,
            ModelProviderFailureKind failureKind,
            String message,
            String safeDetail
    ) {
        super(message);
        this.errorCode = errorCode;
        this.failureKind = failureKind;
        this.safeDetail = safeDetail;
        this.confirmedRejection = false;
    }

    private ModelProviderException(ModelProviderException failure) {
        super(failure.getMessage(), failure.getCause());
        this.errorCode = failure.errorCode;
        this.failureKind = failure.failureKind;
        this.safeDetail = failure.safeDetail;
        this.confirmedRejection = true;
    }

    /** Independent of retryability. An error code or message alone is never completion proof. */
    public boolean confirmedRejection() {
        return confirmedRejection;
    }

    /**
     * Per synchronous provider invocation, including any structured-output fallback.
     * Only the transport may record a complete, bounded response. Any ambiguous attempt
     * prevents the whole invocation from being classified as a definitive rejection.
     */
    public static final class HttpAttempts {
        private int started;
        private int rejected;

        public void started() {
            started++;
        }

        public void completed(int status) {
            // Exclude timeouts, in-progress/conflict responses, redirects and upstream failures.
            switch (status) {
                case 400, 401, 403, 404, 405, 413, 415, 422, 429 -> rejected++;
                default -> {
                    // No reliable rejection evidence.
                }
            }
        }

        public ModelProviderException classify(ModelProviderException failure) {
            return started > 0 && started == rejected && failure.failureKind != ModelProviderFailureKind.TIMEOUT
                    ? new ModelProviderException(failure)
                    : failure;
        }
    }

    public String errorCode() {
        return errorCode;
    }

    public ModelProviderFailureKind failureKind() {
        return failureKind;
    }

    public String safeDetail() {
        return safeDetail;
    }
}
