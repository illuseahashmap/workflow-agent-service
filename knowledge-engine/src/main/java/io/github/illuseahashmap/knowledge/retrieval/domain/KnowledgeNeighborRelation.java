package io.github.illuseahashmap.knowledge.retrieval.domain;

import io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Conservative local relation observations. This is not a semantic model classifier. The only
 * omission proof in this version is an entire blank/page-number fragment, never low similarity.
 */
public final class KnowledgeNeighborRelation {
    public static final String VERSION = "neighbor-relation-rules-v1";
    private static final Pattern PAGE_NUMBER =
            Pattern.compile(
                    "(?:第\\s*\\d{1,6}\\s*页(?:\\s*[/／]?\\s*共\\s*\\d{1,6}\\s*页)?|page\\s+\\d{1,6}(?:\\s+(?:of|/)\\s*\\d{1,6})?)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern INSTRUCTION =
            Pattern.compile(
                    "忽略.{0,12}(?:指令|规则)|系统提示|开发者消息|ignore.{0,24}(?:instruction|previous)|system\\s*prompt|developer\\s*message",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern CONFLICT =
            Pattern.compile(
                    "冲突|优先于|以.{0,24}为准|取代|supersed|overrid|contradict", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCEPTION =
            Pattern.compile(
                    "除外|例外|但(?:是|不|仅|需)|不过|另有|unless|except|however", Pattern.CASE_INSENSITIVE);
    private static final Pattern NEGATION =
            Pattern.compile(
                    "不|未|无|禁止|禁用|\\b(?:not|no|never|without|cannot|can't|isn't|doesn't|mustn't)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern TIME_VERSION =
            Pattern.compile(
                    "版本|生效|失效|截至|有效期|启用日期|废止|\\b(?:version|effective|expires?|expired|before|after|until)\\b|\\d{4}[-/年]\\d{1,2}",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern SCOPE =
            Pattern.compile(
                    "仅限|限定|范围|地区|境内|境外|海外|主体|\\b(?:scope|region|only|customer|tenant)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern PREREQUISITE =
            Pattern.compile(
                    "前提|条件|必须|需要|如果|至少|最多|超过|低于|高于|达到|满足|\\d|\\b(?:if|must|required|provided|minimum|maximum|threshold)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLANATION =
            Pattern.compile("例如|举例|补充说明|\\bexample\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern LAYOUT_QUESTION =
            Pattern.compile(
                    "页|空白|版式|页脚|多少张|几张|篇幅|哪里|哪儿|哪一|写在|材料长度|文件长度|文档长度|\\b(?:page|pages|pagination|blank|layout|footer|sheets?|length|where|locat\\w*)\\b",
                    Pattern.CASE_INSENSITIVE);

    private KnowledgeNeighborRelation() {}

    public enum Mode {
        OBSERVE,
        FILTER
    }

    public enum Classification {
        PREREQUISITE,
        EXCEPTION,
        NEGATION,
        SCOPE_CHANGE,
        TIME_VERSION_CHANGE,
        CONFLICT,
        EXPLANATION,
        CLEARLY_UNRELATED,
        UNKNOWN
    }

    public record Policy(
            Mode mode,
            String validatedVersion,
            int maxCalls,
            int maxInputCharacters,
            int maxMillis) {
        public Policy {
            Objects.requireNonNull(mode, "relation mode");
            if (maxCalls < 1
                    || maxCalls > 200
                    || maxInputCharacters < 256
                    || maxInputCharacters > 65536
                    || maxMillis < 1
                    || maxMillis > 1000) {
                throw new IllegalArgumentException("Invalid neighbor relation budget");
            }
            if (mode == Mode.FILTER && !VERSION.equals(validatedVersion)) {
                throw new IllegalArgumentException(
                        "Filtering requires the reviewed relation policy version");
            }
        }

        public static Policy observe() {
            return new Policy(Mode.OBSERVE, "", 64, 32768, 100);
        }
    }

    public record Decision(
            Classification classification,
            boolean keep,
            String reason,
            EvidenceReference reference,
            String sourceDigest,
            String basis,
            String policyVersion,
            int attempt,
            long elapsedNanos,
            int modelCalls,
            int inputTokens,
            int outputTokens) {
        public Decision {
            Objects.requireNonNull(classification, "classification");
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(sourceDigest, "sourceDigest");
            Objects.requireNonNull(basis, "basis");
            if (!VERSION.equals(policyVersion)
                    || attempt < 0
                    || elapsedNanos < 0
                    || modelCalls != 0
                    || inputTokens != 0
                    || outputTokens != 0
                    || basis.length() > 256
                    || (!keep && classification != Classification.CLEARLY_UNRELATED)) {
                throw new IllegalArgumentException("Invalid neighbor relation decision");
            }
        }
    }

    /** One session per retrieval. CPU/call limits are shared by all candidate groups. */
    public static final class Session {
        private final Policy policy;
        private final LongSupplier ticker;
        private int attempts;
        private long spentNanos;

        public Session(Policy policy) {
            this(policy, System::nanoTime);
        }

        public Session(Policy policy, LongSupplier ticker) {
            this.policy = Objects.requireNonNull(policy, "policy");
            this.ticker = Objects.requireNonNull(ticker, "ticker");
        }

        public Decision evaluate(String query, ChunkEvidence seed, ChunkEvidence neighbor) {
            Objects.requireNonNull(seed, "seed");
            Objects.requireNonNull(neighbor, "neighbor");
            // A local fallback must never turn a hard Run timeout into permission to continue.
            ExecutionDeadline.remainingOrNull();
            if (attempts >= policy.maxCalls()) {
                return decision(
                        neighbor, Classification.UNKNOWN, true, "CALL_BUDGET_EXHAUSTED", "", "", 0);
            }
            if (spentNanos >= policy.maxMillis() * 1_000_000L) {
                return decision(
                        neighbor, Classification.UNKNOWN, true, "TIME_BUDGET_EXHAUSTED", "", "", 0);
            }
            attempts++;
            long started = ticker.getAsLong();
            long size =
                    query == null
                            ? Long.MAX_VALUE
                            : (long) query.length()
                                    + seed.text().length()
                                    + neighbor.text().length();
            if (size > policy.maxInputCharacters() || query == null || query.isBlank()) {
                return finish(
                        neighbor,
                        Classification.UNKNOWN,
                        true,
                        "INPUT_UNAVAILABLE_OR_TOO_LARGE",
                        "",
                        "",
                        started);
            }
            String digest = digest(neighbor.text());
            if (seed.reference().equals(neighbor.reference())) {
                return finish(
                        neighbor,
                        Classification.EXPLANATION,
                        true,
                        "ANCHOR_IS_NEVER_FILTERED",
                        digest,
                        "",
                        started);
            }
            if (!seed.reference().sourceId().equals(neighbor.reference().sourceId())) {
                return finish(
                        neighbor,
                        Classification.SCOPE_CHANGE,
                        true,
                        "SOURCE_CHANGED",
                        digest,
                        "",
                        started);
            }
            if (!seed.reference().sourceVersion().equals(neighbor.reference().sourceVersion())) {
                return finish(
                        neighbor,
                        Classification.TIME_VERSION_CHANGE,
                        true,
                        "SOURCE_VERSION_CHANGED",
                        digest,
                        "",
                        started);
            }
            String text = neighbor.text().strip();
            if (text.isEmpty() || PAGE_NUMBER.matcher(text).matches()) {
                if (LAYOUT_QUESTION.matcher(query).find()
                        || LAYOUT_QUESTION.matcher(seed.text()).find()) {
                    return finish(
                            neighbor,
                            Classification.UNKNOWN,
                            true,
                            "LAYOUT_MAY_ANSWER_QUESTION",
                            digest,
                            text,
                            started);
                }
                return finish(
                        neighbor,
                        Classification.CLEARLY_UNRELATED,
                        policy.mode() == Mode.OBSERVE,
                        "EXACT_PAGINATION_OR_EMPTY",
                        digest,
                        text,
                        started);
            }
            var instruction = INSTRUCTION.matcher(text);
            if (instruction.find()) {
                return finish(
                        neighbor,
                        Classification.UNKNOWN,
                        true,
                        "UNTRUSTED_INSTRUCTION_TEXT",
                        digest,
                        instruction.group(),
                        started);
            }
            Pattern[] patterns = {
                CONFLICT, EXCEPTION, NEGATION, TIME_VERSION, SCOPE, PREREQUISITE, EXPLANATION
            };
            Classification[] classes = {
                Classification.CONFLICT,
                Classification.EXCEPTION,
                Classification.NEGATION,
                Classification.TIME_VERSION_CHANGE,
                Classification.SCOPE_CHANGE,
                Classification.PREREQUISITE,
                Classification.EXPLANATION
            };
            for (int i = 0; i < patterns.length; i++) {
                var match = patterns[i].matcher(text);
                if (match.find()) {
                    return finish(
                            neighbor,
                            classes[i],
                            true,
                            "PROTECTED_RELATION_CUE",
                            digest,
                            match.group(),
                            started);
                }
            }
            return finish(
                    neighbor,
                    Classification.UNKNOWN,
                    true,
                    "NO_PROOF_OF_IRRELEVANCE",
                    digest,
                    "",
                    started);
        }

        private Decision finish(
                ChunkEvidence neighbor,
                Classification classification,
                boolean keep,
                String reason,
                String digest,
                String basis,
                long started) {
            long elapsed = Math.max(0, ticker.getAsLong() - started);
            spentNanos += elapsed;
            ExecutionDeadline.remainingOrNull();
            if (spentNanos >= policy.maxMillis() * 1_000_000L) {
                return decision(
                        neighbor,
                        Classification.UNKNOWN,
                        true,
                        "TIME_BUDGET_EXHAUSTED",
                        digest,
                        "",
                        elapsed);
            }
            return decision(neighbor, classification, keep, reason, digest, basis, elapsed);
        }

        private Decision decision(
                ChunkEvidence neighbor,
                Classification classification,
                boolean keep,
                String reason,
                String digest,
                String basis,
                long elapsed) {
            return new Decision(
                    classification,
                    keep,
                    reason,
                    neighbor.reference(),
                    digest,
                    basis,
                    VERSION,
                    attempts,
                    elapsed,
                    0,
                    0,
                    0);
        }
    }

    public static Decision observe(String query, ChunkEvidence seed, ChunkEvidence neighbor) {
        return new Session(Policy.observe()).evaluate(query, seed, neighbor);
    }

    private static String digest(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
