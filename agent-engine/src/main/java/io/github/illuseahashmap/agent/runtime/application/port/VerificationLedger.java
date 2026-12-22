package io.github.illuseahashmap.agent.runtime.application.port;

import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

public interface VerificationLedger {
    String lookup(AuthorizedRun run, String candidate, String digest);

    boolean claim(AuthorizedRun run, String candidate, String digest, String model, String call);

    void finish(
            AuthorizedRun run, String call, String reason, String responseDigest, String result);
}
