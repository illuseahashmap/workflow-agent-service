package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphFamilyPrices.Card;
import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphFamilyPrices.Rate;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.Map;
import java.util.UUID;

/** No network or independent transactions here. Callers own the capacity lock through commit. */
final class JdbcGraphFamilySpending {
    private static final String INVALID = "GRAPH_FAMILY_PRICE_INVALID";
    private static final String CONFLICT = "GRAPH_FAMILY_USAGE_CONFLICT";
    private static final String TOKEN_LIMIT = "GRAPH_FAMILY_TOKEN_LIMIT";
    private static final String COST_LIMIT = "GRAPH_FAMILY_COST_LIMIT";
    private static final String FAMILY = """
            FROM agent_run r
            JOIN agent_graph_family_budget b ON b.tenant_code=r.tenant_code
                AND b.root_run_id=COALESCE(r.parent_run_id,r.id)
            JOIN agent_run root ON root.tenant_code=b.tenant_code AND root.id=b.root_run_id
            WHERE r.tenant_code=:tenant AND r.id=:run
            """;
    private final NamedParameterJdbcTemplate jdbc;
    private final GraphFamilyPrices prices;

    JdbcGraphFamilySpending(NamedParameterJdbcTemplate jdbc, GraphFamilyPrices prices) {
        this.jdbc = jdbc;
        this.prices = prices;
    }

    record Family(String tenant, long root, long run, String primary, String frozen) {}
    private record Limits(long tokens, long micros) {}
    private record Source(String model, long provider, String resource, String url) {}

    void freeze(String tenant, long root, long version) {
        var key = new MapSqlParameterSource("tenant", tenant).addValue("root", root).addValue("version", version);
        var configured = jdbc.query("""
                SELECT max_group_tokens,max_group_cost_micros FROM agent_version_runtime
                WHERE tenant_code=:tenant AND agent_version_id=:version AND max_group_tokens IS NOT NULL
                """, key, (rs, n) -> new Limits(rs.getLong(1), rs.getLong(2)));
        if (configured.isEmpty()) {
            return;
        }
        var limits = configured.getFirst();
        var sources = jdbc.query("""
                SELECT v.model_name,p.id,b.resource_key,p.base_url
                FROM agent_definition_version v
                JOIN agent_provider p ON p.tenant_code=v.tenant_code AND p.id=v.provider_id
                JOIN agent_graph_resource_binding b ON b.tenant_code=v.tenant_code AND b.kind='PROVIDER'
                    AND b.target_id=v.provider_id::text
                WHERE v.tenant_code=:tenant AND v.id=:version AND v.status='PUBLISHED'
                    AND p.provider_type='OPENAI_COMPATIBLE' AND p.enabled=1
                """, key, (rs, n) -> new Source(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4)));
        var source = sources.size() == 1 ? sources.getFirst() : null;
        var card = source == null ? null : prices.active(tenant, source.provider(), source.resource(), source.url());
        var rate = card == null ? null : card.rate(source.model());
        if (rate == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "No trusted price card for the root model and provider");
        }
        if (limits.tokens() < rate.inputCeiling() + rate.outputCeiling()
                || limits.micros() < rate.cost(rate.outputCeiling())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Group budget cannot cover one full root call");
        }
        jdbc.update("""
                INSERT INTO agent_graph_family_budget
                    (tenant_code,root_run_id,max_tokens,max_cost_micros,main_model,card_json,price_version)
                VALUES(:tenant,:root,:tokens,:micros,:model,:card,:price)
                """, key.addValue("tokens", limits.tokens()).addValue("micros", limits.micros())
                .addValue("model", source.model()).addValue("card", card.encode()).addValue("price", card.version()));
    }

    boolean limited(AuthorizedRun run) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + FAMILY + ")", key(run), Boolean.class));
    }

    /** Lock the parent first, before the current Run. V92 propagates stops in that order. */
    Family lock(AuthorizedRun run) {
        if (run.binding().stateSchemaVersion() != 2) {
            return null;
        }
        return jdbc.query("SELECT b.root_run_id,b.main_model,b.card_json " + FAMILY + " FOR UPDATE OF root",
                key(run), (rs, n) -> new Family(run.binding().tenantCode(), rs.getLong(1),
                        run.binding().runId(), rs.getString(2), rs.getString(3))).stream().findFirst().orElse(null);
    }

    Integer outputLimit(Family family, long provider, String model, String url, boolean eligible) {
        Card card = eligible ? current(family, provider) : null;
        Rate rate = card != null && card.baseUrl().equals(url) ? card.rate(model) : null;
        if (rate == null) {
            stop(family, INVALID);
            return null;
        }
        if (Boolean.TRUE.equals(summary(family).get("blocked"))) {
            stop(family, CONFLICT);
            return null;
        }
        return rate.outputCeiling();
    }

    /** Reserve the full billable input ceiling plus the exact maximum output sent to the adapter. */
    boolean hold(Family family, UUID token, UUID attempt, long provider, String model, Integer output,
            String audience) {
        var card = current(family, provider);
        var rate = card == null ? null : card.rate(model);
        if (rate == null || !card.audience().equals(audience) || output == null
                || output <= 0 || output > rate.outputCeiling() || !matchesAccount(token, card.resourceKey())) {
            return stop(family, INVALID);
        }
        var balance = summary(family);
        if (Boolean.TRUE.equals(balance.get("blocked"))) {
            return stop(family, CONFLICT);
        }
        long tokens = rate.inputCeiling() + output;
        long cost = rate.cost(output);
        if (family.root() != family.run()) {
            Rate parent = card.rate(family.primary());
            tokens += parent.inputCeiling() + parent.outputCeiling();
            cost = Math.addExact(cost, parent.cost(parent.outputCeiling()));
        }
        if (tokens > ((Number) balance.get("remainingTokens")).longValue()) {
            return stop(family, TOKEN_LIMIT);
        }
        if (cost > ((Number) balance.get("remainingCostMicros")).longValue()) {
            return stop(family, COST_LIMIT);
        }
        jdbc.update("""
                INSERT INTO agent_graph_family_hold
                    (tenant_code,root_run_id,run_id,call_attempt_id,token,model,provider_id,resource_key,
                     input_ceiling,output_ceiling,input_micros_per_million,output_micros_per_million)
                VALUES(:tenant,:root,:run,:attempt,:token,:model,:provider,:resource,:input,:output,:inRate,:outRate)
                """, key(family).addValue("attempt", attempt).addValue("token", token).addValue("model", model)
                .addValue("provider", provider).addValue("resource", card.resourceKey())
                .addValue("input", rate.inputCeiling()).addValue("output", output)
                .addValue("inRate", rate.inputMicrosPerMillion()).addValue("outRate", rate.outputMicrosPerMillion()));
        return true;
    }

    /** Recheck after a potentially long pre-send pause. Never put a second hold on the same permit. */
    boolean allowWire(Family family, UUID token, UUID attempt, long provider, String audience) {
        var card = current(family, provider);
        if (card == null || !card.audience().equals(audience) || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM agent_graph_family_hold
                 WHERE tenant_code=:tenant AND root_run_id=:root AND run_id=:run AND token=:token
                   AND call_attempt_id=:attempt AND provider_id=:provider AND resource_key=:resource)
                """, key(family).addValue("token", token).addValue("attempt", attempt)
                .addValue("provider", provider).addValue("resource", card.resourceKey()), Boolean.class))) {
            return stop(family, INVALID);
        }
        return !Boolean.TRUE.equals(summary(family).get("blocked")) || stop(family, CONFLICT);
    }

    // Preserve the observed usage even after the lease was lost. A live family cannot
    // continue on a disputed bill, including when the bad observation was the final answer.
    boolean stopIfInconsistent(Family family) {
        if (!Boolean.TRUE.equals(summary(family).get("blocked"))) {
            return false;
        }
        return jdbc.update("""
                INSERT INTO agent_graph_run_stop(tenant_code,run_id,reason)
                SELECT tenant_code,id,:reason FROM agent_run
                WHERE tenant_code=:tenant AND id=:root AND status IN ('QUEUED','RUNNING','PAUSED')
                ON CONFLICT DO NOTHING
                """, key(family).addValue("reason", CONFLICT)) == 1;
    }

    private Card current(Family family, long provider) {
        var cards = jdbc.query("""
                SELECT b.resource_key,p.base_url
                FROM agent_run r
                JOIN agent_definition_version v ON v.id=r.agent_version_id AND v.tenant_code=r.tenant_code
                JOIN agent_provider p ON p.tenant_code=r.tenant_code AND p.id=v.provider_id
                JOIN agent_graph_resource_binding b ON b.tenant_code=r.tenant_code AND b.kind='PROVIDER'
                    AND b.target_id=p.id::text
                WHERE r.tenant_code=:tenant AND r.id=:run AND v.status='PUBLISHED'
                    AND p.id=:provider AND p.enabled=1 AND p.provider_type='OPENAI_COMPATIBLE'
                """, key(family).addValue("provider", provider),
                (rs, n) -> prices.active(family.tenant(), provider, rs.getString(1), rs.getString(2)));
        var card = cards.size() == 1 ? cards.getFirst() : null;
        return card != null && family.frozen().equals(card.encode()) ? card : null;
    }

    private boolean matchesAccount(UUID token, String resource) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT count(*)=1 AND min(resource_key)=:resource
                FROM agent_graph_call_allocation WHERE token=:token
                """, Map.of("token", token, "resource", resource), Boolean.class));
    }

    private Map<String, Object> summary(Family family) {
        return java.util.Objects.requireNonNull(
                JdbcGraphFamilyLedger.summary(jdbc, family.tenant(), family.run()));
    }

    private boolean stop(Family family, String reason) {
        jdbc.update("""
                INSERT INTO agent_graph_run_stop(tenant_code,run_id,reason)
                VALUES(:tenant,:root,:reason) ON CONFLICT DO NOTHING
                """, key(family).addValue("reason", reason));
        return false;
    }

    private static MapSqlParameterSource key(Family family) {
        return new MapSqlParameterSource("tenant", family.tenant())
                .addValue("root", family.root()).addValue("run", family.run());
    }

    private static MapSqlParameterSource key(AuthorizedRun run) {
        return new MapSqlParameterSource("tenant", run.binding().tenantCode()).addValue("run", run.binding().runId());
    }
}
