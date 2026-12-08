"""Shared bounded evaluation requests. No retries, model guesses or paid calls on import."""
import json
import time

ROLES = ("answer", "summary", "relation", "judge")


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True)


def output_limits(default, **overrides):
    values = {role: default if overrides.get(role) is None else overrides[role] for role in ROLES}
    if any(type(v) is not int or not 256 <= v <= 32768 for v in values.values()):
        raise ValueError("role output limits must be integers in [256,32768]")
    return values


def request_options(config):
    # Operator must verify these options against the endpoint. Never infer from a model name.
    opts = config.get("requestOptions", {})
    if not isinstance(opts, dict) or set(opts) - {"thinking", "reasoning_effort"}:
        raise ValueError("unsupported requestOptions; only verified thinking OR reasoning_effort")
    if len(opts) > 1:
        raise ValueError("configure only one reasoning control")
    if "thinking" in opts and opts["thinking"] != {"type": "disabled"}:
        raise ValueError("thinking accepts only explicit disabled")
    if "reasoning_effort" in opts and opts["reasoning_effort"] not in ("none", "minimal", "low", "medium", "high"):
        raise ValueError("invalid reasoning_effort")
    return opts


class Budget:
    def __init__(self, context_tokens, output_tokens, total_tokens, max_calls,
                 role_limits=None, answer_reserve=0):
        self.context = context_tokens
        self.output = output_tokens
        self.limits = role_limits or output_limits(output_tokens)
        self.remaining = total_tokens
        self.max_calls = max_calls
        self.answer_reserve = answer_reserve
        self.calls = []
        self.denied = []

    def invoke(self, provider, prompt, payload, role):
        limit = self.limits[role]
        estimate = len((prompt + encode(payload)).encode("utf-8")) + 512
        reserve = estimate + limit
        protected = self.answer_reserve if role in ("summary", "relation") else 0
        reason = ("CONTEXT_LIMIT" if reserve > self.context else
                  "CALL_LIMIT" if len(self.calls) >= self.max_calls or
                  (protected and len(self.calls) >= self.max_calls - 1) else
                  "TOTAL_LIMIT" if reserve > self.remaining else
                  "ANSWER_RESERVE" if reserve + protected > self.remaining else None)
        if reason:
            denial = {"status": "BUDGET_DENIED", "role": role, "budgetReason": reason,
                      "requestedOutputTokens": limit}
            self.denied.append(denial)
            return denial
        self.remaining -= reserve
        result = provider(prompt, payload, role)
        result.update(role=role, reservedEstimatedTokens=reserve, requestedOutputTokens=limit)
        usage = result.get("usage", {})
        actual = usage.get("total_tokens") if isinstance(usage, dict) else None
        if type(actual) is int and actual > reserve:
            self.remaining -= actual - reserve
        self.calls.append(result)
        return result


class ChatProvider:
    def __init__(self, configs, limits, redact, timeout=90):
        self.configs = configs
        self.limits = limits
        self.redact = redact
        self.timeout = timeout
        self.blocked = False
        for cfg in configs.values():
            if (not all(isinstance(cfg.get(k), str) and cfg[k] for k in ("baseUrl", "model", "apiKey"))
                    or not cfg["baseUrl"].startswith("https://")):
                raise ValueError("HTTPS baseUrl, model, apiKey required")
            request_options(cfg)

    def __call__(self, prompt, payload, role):
        import httpx
        if self.blocked:
            return {"status": "PROVIDER_BLOCKED", "role": role}
        cfg = self.configs[role]
        limit = self.limits[role]
        record = {"role": role, "model": cfg["model"], "requestedOutputTokens": limit,
                  "requestOptions": request_options(cfg), "status": "ERROR"}
        started = time.monotonic()
        try:
            with httpx.Client(timeout=self.timeout, follow_redirects=False) as client:
                response = client.post(cfg["baseUrl"].rstrip("/") + "/chat/completions",
                    headers={"Authorization": "Bearer " + cfg["apiKey"]},
                    json={"model": cfg["model"], "max_tokens": limit, **request_options(cfg),
                          "messages": [{"role": "system", "content": prompt},
                                       {"role": "user", "content": encode(payload)}]})
            record.update(status="HTTP_ERROR", httpStatus=response.status_code)
            if response.status_code in (401, 402, 403, 429):
                self.blocked = True
            if response.is_success:
                body = response.json()
                choice = body["choices"][0]
                content = choice["message"].get("content")
                usage = body.get("usage", {})
                finish = choice.get("finish_reason")
                reasoning = usage.get("completion_tokens_details", {}).get("reasoning_tokens") if isinstance(usage, dict) else None
                record.update(status="OUTPUT_LIMIT" if finish == "length" else
                              "SUCCESS" if finish == "stop" and isinstance(content, str) and content.strip() else "INVALID_RESPONSE",
                              content=content, usage=usage, finishReason=finish,
                              reasoningTokens=reasoning, visibleCharacters=len(content) if isinstance(content, str) else 0)
                if finish == "length":
                    record["outputLimitKind"] = "NO_VISIBLE_OUTPUT" if not content else "TRUNCATED_VISIBLE_OUTPUT"
        except Exception as failure:
            record["errorType"] = type(failure).__name__
        record["latencySeconds"] = time.monotonic() - started
        return self.redact(record, [c["apiKey"] for c in self.configs.values()])


def failure_counts(rows):
    from collections import Counter
    counts = Counter()
    for row in rows:
        for call in row.get("calls", []) + row.get("deniedCalls", []) + ([row["judgeCall"]] if row.get("judgeCall") else []):
            if call.get("status") != "SUCCESS":
                counts[(call.get("role", "unknown"), call.get("status", "UNKNOWN"),
                        call.get("outputLimitKind") or call.get("budgetReason") or "OTHER")] += 1
    return [{"role": r, "status": s, "kind": k, "count": v} for (r, s, k), v in sorted(counts.items())]
