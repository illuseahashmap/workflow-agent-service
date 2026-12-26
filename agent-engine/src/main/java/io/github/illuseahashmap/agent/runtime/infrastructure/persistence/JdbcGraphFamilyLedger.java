package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/** One snapshot for admission and the tenant-facing trace. Neither path reads private V94 evidence.
 * There is at most one row per physical attempt, even after retries, takeover or repeated disputes. */
public final class JdbcGraphFamilyLedger {
    private JdbcGraphFamilyLedger() {}

    public static Map<String, Object> summary(NamedParameterJdbcTemplate jdbc, String tenant, long runId) {
        return jdbc.query("""
                SELECT b.root_run_id,b.price_version,b.max_tokens,b.max_cost_micros,
                       h.call_attempt_id,h.input_ceiling,h.output_ceiling,
                       h.input_micros_per_million,h.output_micros_per_million,
                       u.input_tokens,u.output_tokens,u.call_attempt_id IS NULL AS unmeasured,
                       d.call_attempt_id IS NOT NULL AS disputed
                FROM agent_run r
                JOIN agent_graph_family_budget b
                  ON b.tenant_code=r.tenant_code AND b.root_run_id=COALESCE(r.parent_run_id,r.id)
                LEFT JOIN agent_graph_family_hold h
                  ON h.tenant_code=b.tenant_code AND h.root_run_id=b.root_run_id
                LEFT JOIN agent_graph_budget_usage u
                  ON u.tenant_code=h.tenant_code AND u.run_id=h.run_id AND u.call_attempt_id=h.call_attempt_id
                LEFT JOIN agent_graph_family_dispute d
                  ON d.tenant_code=h.tenant_code AND d.run_id=h.run_id AND d.call_attempt_id=h.call_attempt_id
                WHERE r.tenant_code=:tenant AND r.id=:run
                """, Map.of("tenant", tenant, "run", runId), rows -> {
                    if (!rows.next()) {
                        return null;
                    }
                    long maxTokens = rows.getLong("max_tokens");
                    long maxCost = rows.getLong("max_cost_micros");
                    var result = new LinkedHashMap<String, Object>();
                    result.put("rootRunId", rows.getString("root_run_id"));
                    result.put("currency", "CNY");
                    result.put("priceVersion", rows.getString("price_version"));
                    result.put("maxTokens", maxTokens);
                    result.put("maxCostMicros", maxCost);
                    var used = new Amount();
                    var held = new Amount();
                    long pending = 0;
                    boolean blocked = false;
                    do {
                        if (rows.getObject("call_attempt_id") == null) {
                            break; // Newly frozen, no attempts yet.
                        }
                        long inputCap = rows.getLong("input_ceiling");
                        long outputCap = rows.getLong("output_ceiling");
                        long inputRate = rows.getLong("input_micros_per_million");
                        long outputRate = rows.getLong("output_micros_per_million");
                        boolean missing = rows.getBoolean("unmeasured");
                        boolean disputed = rows.getBoolean("disputed");
                        // An absent measurement contributes nothing to 'used', but its whole
                        // ceiling remains in 'held'. A measured zero is a different fact.
                        long input = missing ? 0 : rows.getLong("input_tokens");
                        long output = missing ? 0 : rows.getLong("output_tokens");
                        boolean anomaly = disputed || input > inputCap || output > outputCap;
                        blocked |= anomaly;
                        if (missing || disputed) {
                            pending++;
                        }
                        used.add(input, inputRate);
                        used.add(output, outputRate);
                        if (missing || anomaly) {
                            held.topUp(input, inputCap, inputRate);
                            held.topUp(output, outputCap, outputRate);
                        }
                    } while (rows.next());
                    var tokens = BigInteger.valueOf(maxTokens).subtract(used.tokens).subtract(held.tokens);
                    var cost = BigInteger.valueOf(maxCost).subtract(used.cost).subtract(held.cost);
                    blocked |= tokens.signum() < 0 || cost.signum() < 0;
                    result.put("usedTokens", number(used.tokens));
                    result.put("usedCostMicros", number(used.cost));
                    result.put("heldTokens", number(held.tokens));
                    result.put("heldCostMicros", number(held.cost));
                    result.put("remainingTokens", blocked ? 0L : tokens.longValueExact());
                    result.put("remainingCostMicros", blocked ? 0L : cost.longValueExact());
                    result.put("pendingCalls", pending);
                    result.put("blocked", blocked);
                    return result;
                });
    }

    // Preserve even a pathological over-limit observation without wrapping available credit.
    private static Number number(BigInteger value) {
        return value.bitLength() <= 63 ? Long.valueOf(value.longValueExact()) : value;
    }

    private static final class Amount {
        private static final BigInteger MILLION = BigInteger.valueOf(1_000_000);
        private BigInteger tokens = BigInteger.ZERO;
        private BigInteger cost = BigInteger.ZERO;

        private static BigInteger charge(long count, long rate) {
            return BigInteger.valueOf(count).multiply(BigInteger.valueOf(rate))
                    .add(MILLION.subtract(BigInteger.ONE)).divide(MILLION);
        }

        void add(long count, long rate) {
            tokens = tokens.add(BigInteger.valueOf(count));
            cost = cost.add(charge(count, rate));
        }

        void topUp(long measured, long ceiling, long rate) {
            if (measured < ceiling) {
                tokens = tokens.add(BigInteger.valueOf(ceiling - measured));
                // Round each direction once per request, never charge the same fraction twice.
                cost = cost.add(charge(ceiling, rate).subtract(charge(measured, rate)));
            }
        }
    }
}
