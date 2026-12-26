package io.github.illuseahashmap.agent.definition.application.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.definition.application.AgentDefinitionService;
import io.github.illuseahashmap.agent.definition.application.dto.AgentDefinitionCommand;
import io.github.illuseahashmap.agent.definition.application.dto.AgentDefinitionView;
import io.github.illuseahashmap.agent.definition.application.dto.AgentVersionCommand;
import io.github.illuseahashmap.agent.definition.application.dto.AgentVersionView;
import io.github.illuseahashmap.agent.definition.application.dto.PublishedAgentVersionView;
import io.github.illuseahashmap.agent.definition.application.port.AgentToolCatalogPort;
import io.github.illuseahashmap.agent.definition.application.port.CitationPublicationPort;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinition;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionRepository;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersionRepository;
import io.github.illuseahashmap.agent.definition.domain.AgentExecutionMode;
import io.github.illuseahashmap.agent.definition.domain.AgentVersionStatus;
import io.github.illuseahashmap.agent.provider.domain.AgentProvider;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderRepository;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderType;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphToolPolicy;
import io.github.illuseahashmap.workflow.shared.context.CurrentPrincipalProvider;
import io.github.illuseahashmap.workflow.shared.context.TenantProvider;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import io.github.illuseahashmap.workflow.shared.model.PageSlice;
import io.github.illuseahashmap.workflow.shared.response.PageResult;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;

@Service
public class AgentDefinitionServiceImpl implements AgentDefinitionService {

    @Autowired(required = false)
    private io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding
            runtimeBinding;

    @Autowired
    private io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy
            contextBudget;

    private final AgentDefinitionRepository definitionRepository;
    private final AgentDefinitionVersionRepository versionRepository;
    private final AgentProviderRepository providerRepository;
    private final TenantProvider tenantProvider;
    private final CurrentPrincipalProvider principalProvider;
    private final ObjectMapper objectMapper;
    private final AgentOutputSchemaValidator outputSchemaValidator;
    private final AgentToolCatalogPort toolCatalog;
    private final CitationPublicationPort citationPublication;

    @Autowired
    public AgentDefinitionServiceImpl(
            AgentDefinitionRepository definitionRepository,
            AgentDefinitionVersionRepository versionRepository,
            AgentProviderRepository providerRepository,
            TenantProvider tenantProvider,
            CurrentPrincipalProvider principalProvider,
            ObjectMapper objectMapper,
            AgentOutputSchemaValidator outputSchemaValidator,
            AgentToolCatalogPort toolCatalog,
            CitationPublicationPort citationPublication) {
        this.definitionRepository = definitionRepository;
        this.versionRepository = versionRepository;
        this.providerRepository = providerRepository;
        this.tenantProvider = tenantProvider;
        this.principalProvider = principalProvider;
        this.objectMapper = objectMapper;
        this.outputSchemaValidator = outputSchemaValidator;
        this.toolCatalog = toolCatalog;
        this.citationPublication = citationPublication;
    }

    public AgentDefinitionServiceImpl(
            AgentDefinitionRepository definitionRepository,
            AgentDefinitionVersionRepository versionRepository,
            AgentProviderRepository providerRepository,
            TenantProvider tenantProvider,
            CurrentPrincipalProvider principalProvider,
            ObjectMapper objectMapper) {
        this(
                definitionRepository,
                versionRepository,
                providerRepository,
                tenantProvider,
                principalProvider,
                objectMapper,
                new AgentOutputSchemaValidator(objectMapper),
                new io.github.illuseahashmap.agent.runtime.application.AgentToolRegistry(List.of()),
                (t, p, c) -> false);
    }

    @Override
    public PageResult<AgentDefinitionView> page(
            Integer pageNum, Integer pageSize, String keyword, Boolean enabled) {
        int normalizedPageNum = normalizePageNum(pageNum);
        int normalizedPageSize = normalizePageSize(pageSize);
        String tenantCode = tenantCode();
        PageSlice<AgentDefinition> page =
                definitionRepository.page(
                        new AgentDefinitionRepository.PageCriteria(
                                normalizedPageNum,
                                normalizedPageSize,
                                tenantCode,
                                normalizeNullable(keyword),
                                enabled));
        return new PageResult<>(
                page.total(),
                page.pageNumber(),
                page.pageSize(),
                page.items().stream().map(this::toView).toList());
    }

    @Override
    public PageResult<PublishedAgentVersionView> publishedVersions(
            Integer pageNum, Integer pageSize, String keyword, Long versionId) {
        int normalizedPageNum = normalizePageNum(pageNum);
        int normalizedPageSize = normalizePageSize(pageSize);
        PageSlice<AgentDefinitionVersionRepository.PublishedVersion> page =
                versionRepository.pagePublished(
                        new AgentDefinitionVersionRepository.PublishedVersionCriteria(
                                normalizedPageNum,
                                normalizedPageSize,
                                tenantCode(),
                                normalizeNullable(keyword),
                                versionId));
        return new PageResult<>(
                page.total(),
                page.pageNumber(),
                page.pageSize(),
                page.items().stream().map(this::toPublishedVersionView).toList());
    }

    private PublishedAgentVersionView toPublishedVersionView(
            AgentDefinitionVersionRepository.PublishedVersion version) {
        return new PublishedAgentVersionView(
                version.id(),
                version.definitionId(),
                version.agentCode(),
                version.agentName(),
                version.version(),
                version.executionMode(),
                version.timeoutSeconds(),
                version.inputSchema(),
                version.outputSchema(),
                contractFingerprint(version));
    }

    private String contractFingerprint(AgentDefinitionVersionRepository.PublishedVersion version) {
        try {
            String contract =
                    version.executionMode()
                            + "\n"
                            + version.timeoutSeconds()
                            + "\n"
                            + nullToEmpty(version.inputSchema())
                            + "\n"
                            + nullToEmpty(version.outputSchema());
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(contract.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AgentDefinitionView create(AgentDefinitionCommand command) {
        String tenantCode = tenantCode();
        String code = command.code().trim();
        assertUniqueCode(tenantCode, code, null);
        AgentDefinition saved =
                definitionRepository.save(
                        new AgentDefinition(
                                null,
                                tenantCode,
                                code,
                                command.name().trim(),
                                normalizeNullable(command.description()),
                                command.enabled(),
                                null,
                                null));
        createInitialDraft(saved);
        return toView(saved);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AgentDefinitionView update(long id, AgentDefinitionCommand command) {
        String tenantCode = tenantCode();
        AgentDefinition existing = requireDefinition(tenantCode, id);
        if (!existing.code().equals(command.code().trim())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Agent code cannot be changed");
        }
        AgentDefinition updated =
                new AgentDefinition(
                        id,
                        tenantCode,
                        existing.code(),
                        command.name().trim(),
                        normalizeNullable(command.description()),
                        command.enabled(),
                        existing.createdAt(),
                        existing.updatedAt());
        definitionRepository.update(updated);
        return toView(requireDefinition(tenantCode, id));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(long id) {
        String tenantCode = tenantCode();
        AgentDefinition definition = requireDefinition(tenantCode, id);
        boolean hasPublishedVersion =
                versionRepository.findByDefinition(tenantCode, id).stream()
                        .anyMatch(AgentDefinitionVersion::published);
        if (hasPublishedVersion) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "Published Agent definitions cannot be deleted; disable or keep the version"
                            + " history");
        }
        if (!definitionRepository.deleteIfUnused(tenantCode, definition.id())) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "Agent definition is in use or has execution history and cannot be deleted");
        }
    }

    @Override
    public List<AgentVersionView> versions(long definitionId) {
        String tenantCode = tenantCode();
        requireDefinition(tenantCode, definitionId);
        return versionRepository.findByDefinition(tenantCode, definitionId).stream()
                .map(this::toVersionView)
                .toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AgentVersionView createDraft(long definitionId) {
        String tenantCode = tenantCode();
        requireDefinition(tenantCode, definitionId);
        AgentDefinitionVersion latest =
                versionRepository.findLatest(tenantCode, definitionId).orElse(null);
        if (latest != null && !latest.published()) {
            throw new BusinessException(
                    ErrorCode.CONFLICT, "Complete or publish the existing draft first");
        }
        AgentDefinitionVersion draft =
                latest == null
                        ? newDraft(definitionId, 1, null)
                        : newDraft(definitionId, latest.version() + 1, latest);
        return toVersionView(versionRepository.save(draft));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AgentVersionView updateDraft(
            long definitionId, long versionId, AgentVersionCommand command) {
        String tenantCode = tenantCode();
        requireDefinition(tenantCode, definitionId);
        AgentDefinitionVersion existing = requireVersion(tenantCode, definitionId, versionId);
        if (existing.published()) {
            throw new BusinessException(
                    ErrorCode.CONFLICT, "Published Agent versions are immutable");
        }
        validateInputSchema(command.inputSchema());
        validateOutputSchema(command.outputSchema());
        validateProvider(tenantCode, command.providerId(), false);
        AgentDefinitionVersion updated =
                new AgentDefinitionVersion(
                        existing.id(),
                        tenantCode,
                        definitionId,
                        existing.version(),
                        AgentVersionStatus.DRAFT,
                        command.executionMode(),
                        command.providerId(),
                        normalizeNullable(command.modelName()),
                        command.systemPrompt() == null ? "" : command.systemPrompt().trim(),
                        command.timeoutSeconds(),
                        command.failurePolicy(),
                        normalizeNullable(command.inputSchema()),
                        normalizeNullable(command.outputSchema()),
                        existing.createdBy(),
                        null,
                        null,
                        existing.createdAt(),
                        existing.updatedAt(),
                        toolSetJson(command.toolCodes()),
                        command.retrievalProfileVersionId(),
                        draftPolicy(command, existing));
        versionRepository.updateDraft(updated);
        return toVersionView(requireVersion(tenantCode, definitionId, versionId));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AgentVersionView publish(long definitionId, long versionId) {
        String tenantCode = tenantCode();
        AgentDefinition definition = requireDefinition(tenantCode, definitionId);
        if (!definition.enabled()) {
            throw new BusinessException(
                    ErrorCode.CONFLICT, "Enable the Agent definition before publishing");
        }
        AgentDefinitionVersion version = requireVersion(tenantCode, definitionId, versionId);
        if (version.published()) {
            return toVersionView(version);
        }
        if (version.executionMode() != AgentExecutionMode.MODEL_ONLY
                && version.executionMode() != AgentExecutionMode.PLATFORM_AGENT) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "The selected Agent execution mode is not available yet");
        }
        AgentProvider provider = validateProvider(tenantCode, version.providerId(), true);
        String effectiveModel =
                StringUtils.hasText(version.modelName())
                        ? version.modelName()
                        : provider.defaultModel();
        io.github.illuseahashmap.agent.runtime.application.graph.GraphToolPolicy toolPolicy = null;
        if (StringUtils.hasText(version.outputSchema()) || version.toolPolicyJson() != null) {
            var memoryCodec =
                    new io.github.illuseahashmap.agent.runtime.application.graph
                            .GraphGatewayCodec();
            try {
                toolPolicy = io.github.illuseahashmap.agent.runtime.application.graph.GraphToolPolicy
                        .parseVersion(version, memoryCodec);
                if (toolPolicy != null) {
                    if (runtimeBinding == null || version.executionMode() != AgentExecutionMode.PLATFORM_AGENT) {
                        throw new BusinessException(ErrorCode.BAD_REQUEST,
                                "Tool policy requires a LangGraph platform agent");
                    }
                    var binding = runtimeBinding.read(tenantCode, versionId);
                    if (!"LANGGRAPH".equals(binding.backend()) || binding.stateSchemaVersion() != 2) {
                        throw new BusinessException(ErrorCode.BAD_REQUEST, "Tool policy requires LangGraph v2");
                    }
                    toolPolicy.requireCapacity(version.outputSchema(), binding.maxModelCalls(),
                            binding.maxToolCalls(), memoryCodec);
                    toolPolicy.requireBound(parseToolCodes(version.toolSetJson()));
                    toolPolicy.requireInputSchema(version.inputSchema(), memoryCodec);
                }
                var verification =
                        io.github.illuseahashmap.agent.runtime.application.graph
                                .EvidenceVerification.policy(
                                version.outputSchema(), version.modelName());
                if (verification != null) {
                    if (runtimeBinding == null
                            || !StringUtils.hasText(version.modelName())
                            || version.executionMode() != AgentExecutionMode.PLATFORM_AGENT
                            || version.retrievalProfileVersionId() == null
                            || !parseToolCodes(version.toolSetJson()).contains("knowledge_search")
                            || version.failurePolicy()
                                    != io.github.illuseahashmap.agent.definition.domain
                                            .AgentFailurePolicy.MANUAL_REVIEW) {
                        throw new BusinessException(
                                ErrorCode.BAD_REQUEST,
                                "Verification requires a knowledge agent, explicit model and manual"
                                        + " review");
                    }
                    var config = runtimeBinding.read(tenantCode, versionId);
                    if (!"LANGGRAPH".equals(config.backend())
                            || config.stateSchemaVersion() != 2
                            || config.maxModelCalls() < 3
                            || config.maxToolCalls() < 1) {
                        throw new BusinessException(
                                ErrorCode.BAD_REQUEST,
                                "Verification requires LangGraph v2 and model/tool capacity");
                    }
                    var policy =
                            memoryCodec.read(
                                    memoryCodec.write(
                                            memoryCodec
                                                    .read(
                                                            version.outputSchema()
                                                                    .getBytes(
                                                                            StandardCharsets.UTF_8),
                                                            JsonNode.class)
                                                    .path("x-graph-memory")),
                                    io.github.illuseahashmap.agent.runtime.application.graph
                                            .GraphMemory.Policy.class);
                    io.github.illuseahashmap.agent.runtime.application.graph.GraphMemoryDeployment
                            .requireModel(config.artifactDigest(), verification.model(), policy);
                }
            } catch (
                    io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException
                            invalid) {
                throw new BusinessException(
                        ErrorCode.BAD_REQUEST,
                        "Invalid tool or verification policy or unverified model limits");
            }
            var memoryNode = !StringUtils.hasText(version.outputSchema()) ? null
                    : memoryCodec.read(version.outputSchema().getBytes(StandardCharsets.UTF_8),
                            JsonNode.class).get("x-graph-memory");
            if (memoryNode != null) {
                var memoryPolicy =
                        memoryCodec.read(
                                memoryCodec.write(memoryNode),
                                io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory
                                        .Policy.class);
                io.github.illuseahashmap.agent.runtime.application.graph.GraphMemoryDeployment
                        .requirePublication(effectiveModel, memoryPolicy);
            }
        }
        if (provider.type() == AgentProviderType.OPENAI_COMPATIBLE
                && !StringUtils.hasText(effectiveModel)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "A model is required before publishing");
        }
        if (!StringUtils.hasText(version.systemPrompt())) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "System prompt is required before publishing");
        }
        validateOutputSchema(version.outputSchema());
        validateInputSchema(version.inputSchema());
        validateToolSet(version.toolSetJson(), version.executionMode());
        validateDelegation(version, toolPolicy);
        try {
            var evidence =
                    io.github.illuseahashmap.agent.definition.domain.EvidenceContract.parse(
                            objectMapper, version.outputSchema());
            if (evidence != null) {
                var bound = new java.util.HashSet<String>();
                objectMapper.readTree(version.toolSetJson()).forEach(t -> bound.add(t.asText()));
                if (version.executionMode() != AgentExecutionMode.PLATFORM_AGENT
                        || !bound.contains("knowledge_search")
                        || evidence.decisions().values().stream()
                                .anyMatch(r -> !bound.contains(r.tool()))
                        || version.retrievalProfileVersionId() == null
                        || !citationPublication.containsAll(
                                tenantCode,
                                version.retrievalProfileVersionId(),
                                evidence.requiredCitations())
                        || !"string"
                                .equals(
                                        objectMapper
                                                .readTree(version.inputSchema())
                                                .path("properties")
                                                .path(evidence.subjectField())
                                                .path("type")
                                                .asText())) {
                    throw io.github.illuseahashmap.agent.definition.domain.EvidenceContract
                            .invalid();
                }
            }
            var claim =
                    io.github.illuseahashmap.agent.definition.domain.CitationClaim.parse(
                            objectMapper, version.outputSchema());
            if (claim != null) {
                boolean bound = false;
                for (var code : objectMapper.readTree(version.toolSetJson())) {
                    bound |= "knowledge_search".equals(code.textValue());
                }
                var inputSchema =
                        StringUtils.hasText(version.inputSchema())
                                ? objectMapper.readTree(version.inputSchema())
                                : null;
                if (!bound
                        || version.executionMode() != AgentExecutionMode.PLATFORM_AGENT
                        || inputSchema == null
                        || !"number"
                                .equals(
                                        inputSchema
                                                .path("properties")
                                                .path(claim.amountField())
                                                .path("type")
                                                .asText())) {
                    throw new IllegalArgumentException(
                            "Citation claim requires knowledge_search and numeric input");
                }
                if (claim.conditionField() != null
                        && !"string"
                                .equals(
                                        inputSchema
                                                .path("properties")
                                                .path(claim.conditionField())
                                                .path("type")
                                                .asText())) {
                    throw new BusinessException(
                            ErrorCode.BAD_REQUEST,
                            "Citation condition requires a string workflow input");
                }
                if (version.retrievalProfileVersionId() == null
                        || !citationPublication.containsAll(
                                tenantCode,
                                version.retrievalProfileVersionId(),
                                claim.requiredChunks())) {
                    throw new BusinessException(
                            ErrorCode.BAD_REQUEST,
                            "Citation claim requires every reviewed chunk in the bound published"
                                    + " retrieval profile");
                }
            }
            var rule =
                    io.github.illuseahashmap.agent.definition.domain.DecisionBinding.parse(
                            objectMapper, version.outputSchema());
            if (rule != null && version.executionMode() != AgentExecutionMode.PLATFORM_AGENT) {
                throw io.github.illuseahashmap.agent.definition.domain.DecisionBinding.invalid();
            }
            if (rule != null) {
                boolean bound = false;
                for (var code : objectMapper.readTree(version.toolSetJson())) {
                    bound |= rule.tool().equals(code.textValue());
                }
                if (!bound) {
                    throw io.github.illuseahashmap.agent.definition.domain.DecisionBinding
                            .invalid();
                }
            }
        } catch (IllegalArgumentException | java.io.IOException e) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "Decision contract requires a bound platform tool and string output");
        }
        toolCatalog.freezePublication(tenantCode, versionId, version.toolSetJson());
        if (toolPolicy != null) {
            try {
                toolPolicy.requireFixedContext(
                        version.systemPrompt(), version.outputSchema(),
                        toolCatalog.availableToolDefinitions(tenantCode, versionId, version.toolSetJson(), null),
                        contextBudget, new io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec());
            } catch (io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException
                    | io.github.illuseahashmap.agent.runtime.application.AgentExecutionException invalid) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                        "A required tool group is unavailable or exceeds the fixed context budget", invalid);
            }
        }
        versionRepository.publish(
                tenantCode, definitionId, versionId, principalProvider.current().principalId());
        return toVersionView(requireVersion(tenantCode, definitionId, versionId));
    }

    private void validateDelegation(
            AgentDefinitionVersion parent,
            io.github.illuseahashmap.agent.runtime.application.graph.GraphToolPolicy policy) {
        var delegation = policy == null ? null : policy.delegation();
        if (parseToolCodes(parent.toolSetJson()).contains("delegate_agent") != (delegation != null)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Delegation requires an explicit specialist policy");
        }
        if (delegation == null) {
            return;
        }
        String tenant = parent.tenantCode();
        var runtime = runtimeBinding.read(tenant, parent.id());
        if (!StringUtils.hasText(parent.modelName()) || !StringUtils.hasText(parent.inputSchema())
                || parent.timeoutSeconds() <= delegation.reserveSeconds() + 1
                || runtime.maxToolCalls() < policy.requiredTools().size() + delegation.maxChildren() - 1) {
            throw incompatibleSpecialist();
        }
        try {
            var input = objectMapper.readTree(parent.inputSchema());
            if (!"object".equals(input.path("type").textValue())) {
                throw incompatibleSpecialist();
            }
            var codec = new GraphGatewayCodec();
            var minimums = new ArrayList<GraphToolPolicy.MinimumCalls>();
            var output = StringUtils.hasText(parent.outputSchema()) ? objectMapper.readTree(parent.outputSchema()) : null;
            for (var expert : delegation.experts()) {
                var child = versionRepository.findByVersionId(tenant, expert.versionId())
                        .orElseThrow(this::incompatibleSpecialist);
                var binding = runtimeBinding.read(tenant, child.id());
                var tools = parseToolCodes(child.toolSetJson());
                var childOutput = StringUtils.hasText(child.outputSchema()) ? objectMapper.readTree(child.outputSchema()) : null;
                if (!child.published() || child.definitionId() == parent.definitionId()
                        || !requireDefinition(tenant, child.definitionId()).enabled()
                        || child.executionMode() != AgentExecutionMode.PLATFORM_AGENT
                        || !parent.providerId().equals(child.providerId())
                        || !parent.modelName().equals(child.modelName())
                        || !"LANGGRAPH".equals(binding.backend()) || binding.stateSchemaVersion() != 2
                        || !runtime.artifactDigest().equals(binding.artifactDigest())
                        || !StringUtils.hasText(child.inputSchema()) || childOutput == null
                        || !input.equals(objectMapper.readTree(child.inputSchema()))
                        || !"object".equals(childOutput.path("type").asText())
                        || (!tools.isEmpty() && (!tools.equals(List.of("knowledge_search"))
                                || !policy.requiredTools().contains("knowledge_search")
                                || parent.retrievalProfileVersionId() == null
                                || !parent.retrievalProfileVersionId().equals(child.retrievalProfileVersionId())))) {
                    throw incompatibleSpecialist();
                }
                delegation.requireCompatibleResults(output, childOutput);
                var demand = GraphToolPolicy.specialistMinimum(child.outputSchema(), child.toolPolicyJson(), codec);
                demand.requireFits(binding.maxModelCalls(), binding.maxToolCalls());
                minimums.add(demand);
            }
            policy.requireFamilyCapacity(parent.outputSchema(), runtime.maxModelCalls(),
                    runtime.maxToolCalls(), minimums, codec);
        } catch (java.io.IOException | GraphGatewayException invalid) {
            throw incompatibleSpecialist();
        }
    }

    private BusinessException incompatibleSpecialist() {
        return new BusinessException(ErrorCode.BAD_REQUEST,
                "Check specialist publication, runtime, tools, model, budget and input/output contracts");
    }

    private void createInitialDraft(AgentDefinition definition) {
        versionRepository.save(newDraft(definition.id(), 1, null));
    }

    private AgentDefinitionVersion newDraft(
            long definitionId, int version, AgentDefinitionVersion source) {
        return new AgentDefinitionVersion(
                null,
                tenantCode(),
                definitionId,
                version,
                AgentVersionStatus.DRAFT,
                source == null
                        ? io.github.illuseahashmap.agent.definition.domain.AgentExecutionMode
                                .MODEL_ONLY
                        : source.executionMode(),
                source == null ? null : source.providerId(),
                source == null ? null : source.modelName(),
                source == null ? "" : source.systemPrompt(),
                source == null ? 120 : source.timeoutSeconds(),
                source == null
                        ? io.github.illuseahashmap.agent.definition.domain.AgentFailurePolicy
                                .FAIL_PROCESS
                        : source.failurePolicy(),
                source == null ? null : source.inputSchema(),
                source == null ? null : source.outputSchema(),
                principalProvider.current().principalId(),
                null,
                null,
                null,
                null,
                source == null ? "[]" : source.toolSetJson(),
                source == null ? null : source.retrievalProfileVersionId(),
                source == null ? null : source.toolPolicyJson());
    }

    // Old clients omit the separate field. Dropping a policy requires an explicit clear command.
    private String draftPolicy(AgentVersionCommand command, AgentDefinitionVersion existing) {
        try {
            JsonNode schema = StringUtils.hasText(command.outputSchema())
                    ? objectMapper.readTree(command.outputSchema()) : null;
            boolean embedded = schema != null && schema.has("x-graph-tool-policy");
            if ((embedded && command.toolPolicy() != null)
                    || (command.clearToolPolicy() && (embedded || command.toolPolicy() != null))) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                        "Specify only one tool policy source or an explicit clear");
            }
            if (command.clearToolPolicy() || embedded) {
                return null;
            }
            if (command.toolPolicy() != null) {
                String policy = objectMapper.writeValueAsString(command.toolPolicy());
                if (policy.length() > 20000) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "Tool policy is too large");
                }
                return policy;
            }
            if (existing.toolPolicyJson() != null) {
                return existing.toolPolicyJson();
            }
            if (StringUtils.hasText(existing.outputSchema())) {
                var previous = objectMapper.readTree(existing.outputSchema()).get("x-graph-tool-policy");
                if (previous != null) {
                    return previous.toString();
                }
            }
            return null;
        } catch (JsonProcessingException invalid) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid tool policy", invalid);
        }
    }

    private java.util.Map<String, Object> readToolPolicy(String policy) {
        if (policy == null) {
            return null;
        }
        try {
            return objectMapper.readValue(policy, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (JsonProcessingException invalid) {
            throw new BusinessException(ErrorCode.CONFLICT, "Stored tool policy cannot be read", invalid);
        }
    }

    private String toolSetJson(List<String> toolCodes) {
        try {
            var normalized = new LinkedHashSet<String>();
            for (String toolCode : toolCodes == null ? List.<String>of() : toolCodes) {
                if (toolCode == null || toolCode.isBlank()) {
                    throw new BusinessException(
                            ErrorCode.BAD_REQUEST, "Agent tool code must not be blank");
                }
                normalized.add(toolCode.trim());
            }
            return objectMapper.writeValueAsString(normalized);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "Agent tool set is invalid", exception);
        }
    }

    private void validateToolSet(String toolSetJson, AgentExecutionMode executionMode) {
        toolCatalog.validatePublication(tenantCode(), executionMode, toolSetJson);
    }

    private AgentProvider validateProvider(String tenantCode, Long providerId, boolean publishing) {
        if (providerId == null) {
            if (publishing) {
                throw new BusinessException(
                        ErrorCode.BAD_REQUEST, "Provider is required before publishing");
            }
            return null;
        }
        AgentProvider provider =
                providerRepository
                        .findById(tenantCode, providerId)
                        .orElseThrow(
                                () ->
                                        new BusinessException(
                                                ErrorCode.NOT_FOUND,
                                                "Agent Provider does not exist"));
        if (publishing && !provider.enabled()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Selected Agent Provider is disabled");
        }
        if (publishing
                && provider.type() == AgentProviderType.OPENAI_COMPATIBLE
                && !provider.credentialConfigured()) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "Provider credential is required before publishing");
        }
        return provider;
    }

    private void validateOutputSchema(String outputSchema) {
        if (!StringUtils.hasText(outputSchema)) {
            return;
        }
        try {
            outputSchemaValidator.validateDefinition(outputSchema);
        } catch (AgentExecutionException exception) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "Output Schema must be valid JSON", exception);
        }
    }

    private void validateInputSchema(String inputSchema) {
        if (!StringUtils.hasText(inputSchema)) {
            return;
        }
        try {
            outputSchemaValidator.validateDefinition(inputSchema);
        } catch (AgentExecutionException exception) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "Input Schema must be valid JSON", exception);
        }
    }

    private AgentDefinition requireDefinition(String tenantCode, long id) {
        return definitionRepository
                .findById(tenantCode, id)
                .orElseThrow(
                        () ->
                                new BusinessException(
                                        ErrorCode.NOT_FOUND, "Agent definition does not exist"));
    }

    private AgentDefinitionVersion requireVersion(
            String tenantCode, long definitionId, long versionId) {
        return versionRepository
                .findById(tenantCode, definitionId, versionId)
                .orElseThrow(
                        () ->
                                new BusinessException(
                                        ErrorCode.NOT_FOUND, "Agent version does not exist"));
    }

    private void assertUniqueCode(String tenantCode, String code, Long excludedId) {
        if (definitionRepository.existsByCode(tenantCode, code, excludedId)) {
            throw new BusinessException(
                    ErrorCode.CONFLICT, "Agent code already exists in the current tenant");
        }
    }

    private AgentDefinitionView toView(AgentDefinition definition) {
        List<AgentDefinitionVersion> versions =
                versionRepository.findByDefinition(definition.tenantCode(), definition.id());
        Integer latestVersion = versions.isEmpty() ? null : versions.getFirst().version();
        Integer publishedVersion =
                versions.stream()
                        .filter(AgentDefinitionVersion::published)
                        .map(AgentDefinitionVersion::version)
                        .findFirst()
                        .orElse(null);
        return new AgentDefinitionView(
                definition.id(),
                definition.code(),
                definition.name(),
                definition.description(),
                definition.enabled(),
                latestVersion,
                publishedVersion,
                definition.createdAt(),
                definition.updatedAt());
    }

    private AgentVersionView toVersionView(AgentDefinitionVersion version) {
        String providerName =
                version.providerId() == null
                        ? null
                        : providerRepository
                                .findById(version.tenantCode(), version.providerId())
                                .map(AgentProvider::name)
                                .orElse(null);
        return new AgentVersionView(
                version.id(),
                version.definitionId(),
                version.version(),
                version.status(),
                version.executionMode(),
                version.providerId(),
                providerName,
                version.modelName(),
                version.systemPrompt(),
                version.timeoutSeconds(),
                version.failurePolicy(),
                version.inputSchema(),
                version.outputSchema(),
                version.createdBy(),
                version.publishedBy(),
                version.publishedAt(),
                version.createdAt(),
                version.updatedAt(),
                parseToolCodes(version.toolSetJson()),
                version.retrievalProfileVersionId(),
                readToolPolicy(version.toolPolicyJson()));
    }

    private List<String> parseToolCodes(String toolSetJson) {
        try {
            JsonNode root = objectMapper.readTree(toolSetJson);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<String> result = new ArrayList<>();
            root.forEach(
                    node -> {
                        if (node.isTextual() && StringUtils.hasText(node.asText())) {
                            result.add(node.asText());
                        }
                    });
            return List.copyOf(result);
        } catch (JsonProcessingException exception) {
            return List.of();
        }
    }

    private String tenantCode() {
        return tenantProvider.current().tenantCode();
    }

    private int normalizePageNum(Integer pageNum) {
        return pageNum == null || pageNum < 1 ? 1 : pageNum;
    }

    private int normalizePageSize(Integer pageSize) {
        return pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
    }

    private String normalizeNullable(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }
}
