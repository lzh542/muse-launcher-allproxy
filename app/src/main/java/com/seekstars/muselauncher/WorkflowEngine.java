package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 本地确定性多账号联合工作流引擎（Android 纯 Java 实现）。
 * 与 Windows 端 MuseLauncher.Core.WorkflowEngine 共用完全一致的 workflow.json v1 协议。
 */
public final class WorkflowEngine {

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int MAX_NODES_PER_DAG = 30;
    public static final int MAX_L1_INLINE_RETRIES = 2;
    public static final long DEFAULT_LEASE_MS = 30L * 60L * 1000L;
    public static final long DEFAULT_COOLDOWN_MS = 12L * 60L * 60L * 1000L;

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_READY = "READY";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_VERIFYING = "VERIFYING";
    public static final String STATUS_REWORK = "REWORK";
    public static final String STATUS_COMMITTED = "COMMITTED";
    public static final String STATUS_FAILED = "FAILED";

    public static final String[] KNOWN_CAPABILITIES = new String[]{
            "research", "browser", "writing", "code", "image_gen", "video_gen"
    };

    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static final class AccountCapabilityProfile {
        public long accountId;
        public List<String> capabilities = new ArrayList<>();
        public Map<String, Long> capabilityCooldowns = new HashMap<>();
    }

    public static final class WorkflowNode {
        public String nodeId = "";
        public String title = "";
        public List<String> deps = new ArrayList<>();
        public List<String> requiredCaps = new ArrayList<>();
        public String instructions = "";
        public List<String> requiredFields = new ArrayList<>();
        public List<String> acceptanceCriteria = new ArrayList<>();
        public int minArtifacts;
        public boolean criticRequired;
        public String status = STATUS_PENDING;
        public long assignedAccountId;
        public long criticAccountId;
        public int attempt;
        public int l1Retries;
        public int reworkCount;
        public int maxReworks = 3;
        public long claimedAtMs;
        public long leaseExpireAtMs;
        public int graphVersion = 1;
        public String outputJson = "";
        public String outputSummary = "";
        public List<String> artifactItemIds = new ArrayList<>();
        public String reworkFeedback = "";
        public Map<String, List<Long>> trippedAccountsByCap = new HashMap<>();
    }

    public static final class WorkflowState {
        public int schemaVersion = CURRENT_SCHEMA_VERSION;
        public String workspaceId = "";
        public String goal = "";
        public long plannerAccountId;
        public int graphVersion = 1;
        public int replanCount;
        public int maxReplans = 3;
        public String pendingReplanReason = "";
        public long createdAtMs;
        public long updatedAtMs;
        public List<AccountCapabilityProfile> accountProfiles = new ArrayList<>();
        public List<WorkflowNode> nodes = new ArrayList<>();
    }

    public static final class AccountRecommendation {
        public final long accountId;
        public final boolean allCapsSatisfied;
        public final String reason;

        public AccountRecommendation(long accountId, boolean allCapsSatisfied, String reason) {
            this.accountId = accountId;
            this.allCapsSatisfied = allCapsSatisfied;
            this.reason = reason;
        }
    }

    public static final class DispatchPackage {
        public final String workspaceId;
        public final String nodeId;
        public final long targetAccountId;
        public final boolean critic;
        public final String prompt;
        public final SharedSpaceStore.FeedPayload attachment;

        public DispatchPackage(String workspaceId, String nodeId, long targetAccountId,
                               boolean critic, String prompt, SharedSpaceStore.FeedPayload attachment) {
            this.workspaceId = workspaceId;
            this.nodeId = nodeId;
            this.targetAccountId = targetAccountId;
            this.critic = critic;
            this.prompt = prompt;
            this.attachment = attachment;
        }
    }

    public static final class L1SubmitResult {
        public final boolean passed;
        public final String newStatus;
        public final List<String> errors;
        public final String correctionPrompt;
        public final List<String> unlockedNodeIds;

        public L1SubmitResult(boolean passed, String newStatus, List<String> errors,
                              String correctionPrompt, List<String> unlockedNodeIds) {
            this.passed = passed;
            this.newStatus = newStatus;
            this.errors = errors;
            this.correctionPrompt = correctionPrompt;
            this.unlockedNodeIds = unlockedNodeIds;
        }
    }

    public static final class CriticSubmitResult {
        public final String verdict;
        public final String newStatus;
        public final List<String> issues;
        public final List<String> unlockedNodeIds;
        public final String replanPrompt;

        public CriticSubmitResult(String verdict, String newStatus, List<String> issues,
                                  List<String> unlockedNodeIds, String replanPrompt) {
            this.verdict = verdict;
            this.newStatus = newStatus;
            this.issues = issues;
            this.unlockedNodeIds = unlockedNodeIds;
            this.replanPrompt = replanPrompt;
        }
    }

    public static final class CircuitBreakerResult {
        public final boolean poisonPillDetected;
        public final String newStatus;
        public final String message;
        public final long recommendedNextAccountId;

        public CircuitBreakerResult(boolean poisonPillDetected, String newStatus,
                                    String message, long recommendedNextAccountId) {
            this.poisonPillDetected = poisonPillDetected;
            this.newStatus = newStatus;
            this.message = message;
            this.recommendedNextAccountId = recommendedNextAccountId;
        }
    }

    private final Object gate = new Object();
    private final SharedSpaceStore sharedSpace;

    public WorkflowEngine(SharedSpaceStore sharedSpace) {
        if (sharedSpace == null) throw new IllegalArgumentException("sharedSpace == null");
        this.sharedSpace = sharedSpace;
    }

    public WorkflowState getWorkflow(String workspaceId) {
        if (workspaceId == null || workspaceId.isEmpty()) return null;
        synchronized (gate) {
            File wf = tryWorkflowFileNoLock(workspaceId);
            if (wf == null || !wf.isFile()) return null;
            try {
                return loadStateNoLock(workspaceId, wf);
            } catch (IOException e) {
                return null;
            }
        }
    }

    public WorkflowState initWorkflow(String workspaceId, String goal, long plannerAccountId,
                                      Map<Long, List<String>> accountCapabilities) throws IOException {
        if (goal == null || goal.trim().isEmpty()) {
            throw new IllegalArgumentException("Workflow goal cannot be empty");
        }
        SharedSpaceStore.WorkspaceInfo wsInfo = sharedSpace.getWorkspaceInfo(workspaceId);
        if (wsInfo == null) throw new IOException("Workspace not found");
        sharedSpace.ensureAccountBound(workspaceId, plannerAccountId);

        synchronized (gate) {
            long now = System.currentTimeMillis();
            WorkflowState state = new WorkflowState();
            state.schemaVersion = CURRENT_SCHEMA_VERSION;
            state.workspaceId = workspaceId;
            state.goal = goal.trim();
            state.plannerAccountId = plannerAccountId;
            state.graphVersion = 1;
            state.replanCount = 0;
            state.maxReplans = 3;
            state.pendingReplanReason = "";
            state.createdAtMs = now;
            state.updatedAtMs = now;

            for (Long acctId : wsInfo.boundAccountIds) {
                AccountCapabilityProfile prof = new AccountCapabilityProfile();
                prof.accountId = acctId;
                List<String> raw = accountCapabilities != null ? accountCapabilities.get(acctId) : null;
                LinkedHashSet<String> norm = new LinkedHashSet<>();
                if (raw != null && !raw.isEmpty()) {
                    for (String c : raw) {
                        String nc = normalizeCapability(c);
                        if (!nc.isEmpty()) norm.add(nc);
                    }
                } else {
                    norm.addAll(Arrays.asList("research", "browser", "writing", "code"));
                }
                if (norm.isEmpty()) norm.add("writing");
                prof.capabilities.addAll(norm);
                state.accountProfiles.add(prof);
            }
            saveStateNoLock(workspaceId, state);
            return state;
        }
    }

    public String buildPlannerPrompt(String workspaceId, boolean chinese) throws IOException {
        WorkflowState state = getWorkflow(workspaceId);
        if (state == null) throw new IOException("Workflow not initialized");
        SharedSpaceStore.WorkspaceInfo wsInfo = sharedSpace.getWorkspaceInfo(workspaceId);
        if (wsInfo == null) throw new IOException("Workspace not found");

        StringBuilder poolDesc = new StringBuilder();
        for (int i = 0; i < wsInfo.boundAccountIds.size(); i++) {
            long id = wsInfo.boundAccountIds.get(i);
            String name = i < wsInfo.boundAccountNames.size() ? wsInfo.boundAccountNames.get(i) : ("Muse " + id);
            AccountCapabilityProfile prof = findProfile(state, id);
            String caps = prof != null ? join(prof.capabilities, ",") : "writing";
            poolDesc.append("- ").append(name).append(" (id=").append(id).append("): [").append(caps).append("]\n");
        }
        String capsEnum = join(Arrays.asList(KNOWN_CAPABILITIES), ", ");
        if (chinese) {
            return "[多账号联合工作流 · Planner 编译阶段]\n"
                    + "项目名称：" + wsInfo.name + "\n"
                    + "业务总目标：" + state.goal + "\n\n"
                    + "可用参与账号与能力池：\n" + poolDesc + "\n"
                    + "请将上述业务总目标拆解为一个可执行的有向无环图（DAG，建议 2~8 个节点，最多 " + MAX_NODES_PER_DAG + " 个节点），只输出一个标准 JSON 代码块：\n"
                    + "```json\n"
                    + "{\n"
                    + "  \"nodes\": [\n"
                    + "    {\n"
                    + "      \"node_id\": \"N-01\",\n"
                    + "      \"title\": \"节点简短标题\",\n"
                    + "      \"deps\": [],\n"
                    + "      \"required_caps\": [\"research\", \"browser\"],\n"
                    + "      \"instructions\": \"给执行账号的明确任务说明与交付要求\",\n"
                    + "      \"required_fields\": [\"summary\", \"key_findings\"],\n"
                    + "      \"acceptance_criteria\": [\"列出至少 3 项可核验要点\"],\n"
                    + "      \"min_artifacts\": 0,\n"
                    + "      \"critic_required\": false\n"
                    + "    }\n"
                    + "  ]\n"
                    + "}\n"
                    + "```\n"
                    + "约束：1) required_caps 仅限：" + capsEnum + "；2) deps 严禁循环依赖；3) 需交付文件/图片设 min_artifacts>0；4) 关键里程碑设 critic_required=true。";
        }
        return "[Multi-Account Workflow · Planner Compilation]\n"
                + "Project: " + wsInfo.name + "\n"
                + "Goal: " + state.goal + "\n\n"
                + "Bound Account Pool:\n" + poolDesc + "\n"
                + "Decompose into an acyclic DAG (2-8 nodes, max " + MAX_NODES_PER_DAG + ") and output ONE JSON code block with {\"nodes\":[...]} using required_caps from: " + capsEnum + ".";
    }

    public WorkflowState compileDagFromJson(String workspaceId, String rawTextOrJson) throws IOException {
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            List<WorkflowNode> parsed = parseDagNodes(rawTextOrJson, state.graphVersion);
            validateDagAcyclicAndRefs(parsed, null);
            state.nodes = parsed;
            state.pendingReplanReason = "";
            unlockReadyNodesNoLock(state);
            state.updatedAtMs = System.currentTimeMillis();
            saveStateNoLock(workspaceId, state);
            return state;
        }
    }

    public WorkflowState hotPatchSubDag(String workspaceId, String rawTextOrJson) throws IOException {
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            if (state.replanCount >= state.maxReplans) {
                throw new IOException("Reached max replan limit (" + state.maxReplans + ")");
            }
            List<WorkflowNode> committed = new ArrayList<>();
            Set<String> committedIds = new HashSet<>();
            for (WorkflowNode n : state.nodes) {
                if (STATUS_COMMITTED.equals(n.status)) {
                    committed.add(n);
                    committedIds.add(n.nodeId);
                }
            }
            int nextVersion = state.graphVersion + 1;
            List<WorkflowNode> incomingRaw = parseDagNodes(rawTextOrJson, nextVersion);
            List<WorkflowNode> incoming = new ArrayList<>();
            for (WorkflowNode n : incomingRaw) {
                if (!committedIds.contains(n.nodeId)) incoming.add(n);
            }
            if (incoming.isEmpty()) throw new IOException("Sub-DAG contains no new unfinished nodes");
            if (committed.size() + incoming.size() > MAX_NODES_PER_DAG) {
                throw new IOException("Merged DAG exceeds max node limit (" + MAX_NODES_PER_DAG + ")");
            }
            validateDagAcyclicAndRefs(incoming, committedIds);

            state.graphVersion = nextVersion;
            state.replanCount++;
            state.pendingReplanReason = "";
            List<WorkflowNode> merged = new ArrayList<>(committed.size() + incoming.size());
            merged.addAll(committed);
            merged.addAll(incoming);
            state.nodes = merged;
            unlockReadyNodesNoLock(state);
            state.updatedAtMs = System.currentTimeMillis();
            saveStateNoLock(workspaceId, state);
            return state;
        }
    }

    public String buildReplanPrompt(String workspaceId, String reason, boolean chinese) throws IOException {
        WorkflowState state = getWorkflow(workspaceId);
        if (state == null) throw new IOException("Workflow not found");
        StringBuilder committed = new StringBuilder();
        StringBuilder unfinished = new StringBuilder();
        for (WorkflowNode n : state.nodes) {
            if (STATUS_COMMITTED.equals(n.status)) {
                committed.append("- ").append(n.nodeId).append(" (").append(n.title).append("): ")
                        .append(SharedSpaceStore.summarizeText(n.outputSummary, 100))
                        .append(" [artifacts=").append(n.artifactItemIds.size()).append("]\n");
            } else {
                unfinished.append("- ").append(n.nodeId).append(" (").append(n.title).append(") [")
                        .append(n.status).append("]: ").append(n.reworkFeedback).append('\n');
            }
        }
        String why = (reason != null && !reason.trim().isEmpty()) ? reason : state.pendingReplanReason;
        if (chinese) {
            return "[多账号联合工作流 · Sub-DAG 局部热修补]\n"
                    + "业务总目标：" + state.goal + "\n"
                    + "重规划原因：" + why + "\n\n"
                    + "已固化节点（COMMITTED，请直接复用其 node_id 作为上游 deps）：\n"
                    + (committed.length() == 0 ? "- (无)\n" : committed)
                    + "\n原未完成/受阻子图：\n" + unfinished
                    + "\n请仅针对剩余工作输出修补后的 JSON（标准 {\"nodes\":[...]} 格式）。";
        }
        return "[Multi-Account Workflow · Sub-DAG Hot-Patch]\n"
                + "Goal: " + state.goal + "\nReason: " + why + "\n\n"
                + "COMMITTED (preserve & reuse):\n" + committed
                + "\nUnfinished:\n" + unfinished
                + "\nOutput patched Sub-DAG JSON {\"nodes\":[...]}.";
    }

    public AccountRecommendation recommendAccountForNode(String workspaceId, String nodeId, boolean forCritic) throws IOException {
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            SharedSpaceStore.WorkspaceInfo wsInfo = sharedSpace.getWorkspaceInfo(workspaceId);
            if (wsInfo == null) throw new IOException("Workspace not found");
            WorkflowNode node = requireNodeNoLock(state, nodeId);
            long now = System.currentTimeMillis();

            List<Long> bound = wsInfo.boundAccountIds;
            if (bound.isEmpty()) return new AccountRecommendation(0L, false, "No bound accounts");

            List<Long> candidates = new ArrayList<>();
            for (Long id : bound) {
                if (forCritic && bound.size() > 1 && id == node.assignedAccountId) continue;
                candidates.add(id);
            }
            if (candidates.isEmpty()) candidates.addAll(bound);

            List<String> reqCaps = forCritic ? Collections.emptyList() : node.requiredCaps;
            List<Long> eligible = new ArrayList<>();
            for (Long id : candidates) {
                AccountCapabilityProfile prof = findProfile(state, id);
                if (reqCaps.isEmpty() || accountSupportsCaps(prof, reqCaps, now)) {
                    eligible.add(id);
                }
            }

            boolean satisfied = !eligible.isEmpty();
            List<Long> pool = satisfied ? eligible : candidates;
            Collections.sort(pool, Comparator
                    .comparingInt((Long id) -> countActiveLoadNoLock(state, id))
                    .thenComparingInt(id -> countActiveCooldownsNoLock(state, id, now))
                    .thenComparingLong(id -> id));

            long chosen = pool.get(0);
            String reason = forCritic
                    ? (chosen != node.assignedAccountId ? "异号盲审推荐" : "单账号项目复核")
                    : (satisfied ? "能力匹配且负载最低" : "所有绑定号对应能力冷却中，回退最低负载号");
            return new AccountRecommendation(chosen, satisfied, reason);
        }
    }

    public DispatchPackage claimAndBuildDispatch(String workspaceId, String nodeId,
                                                 long targetAccountId, boolean chinese) throws IOException {
        sharedSpace.ensureAccountBound(workspaceId, targetAccountId);
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            WorkflowNode node = requireNodeNoLock(state, nodeId);
            if (!STATUS_READY.equals(node.status) && !STATUS_REWORK.equals(node.status)
                    && !STATUS_RUNNING.equals(node.status)) {
                throw new IOException("Node " + nodeId + " is in state " + node.status);
            }
            long now = System.currentTimeMillis();
            if (!STATUS_RUNNING.equals(node.status) || node.assignedAccountId != targetAccountId) {
                node.attempt++;
                node.l1Retries = 0;
            }
            node.assignedAccountId = targetAccountId;
            node.status = STATUS_RUNNING;
            node.claimedAtMs = now;
            node.leaseExpireAtMs = now + DEFAULT_LEASE_MS;
            state.updatedAtMs = now;
            saveStateNoLock(workspaceId, state);

            LinkedHashSet<String> upstreamArtifacts = new LinkedHashSet<>();
            StringBuilder upstreamBrief = new StringBuilder();
            for (String depId : node.deps) {
                WorkflowNode dep = findNode(state, depId);
                if (dep == null) continue;
                upstreamArtifacts.addAll(dep.artifactItemIds);
                upstreamBrief.append("- ").append(dep.nodeId).append(" (").append(dep.title)
                        .append("): ").append(dep.outputSummary).append('\n');
            }

            SharedSpaceStore.FeedPayload attachment = null;
            if (!upstreamArtifacts.isEmpty()) {
                try {
                    attachment = sharedSpace.prepareFeedPayload(workspaceId, targetAccountId, upstreamArtifacts, chinese);
                } catch (IOException ignored) {
                }
            }
            String prompt = buildExecutionEnvelopePrompt(state, node, upstreamBrief.toString(), attachment, chinese);
            return new DispatchPackage(workspaceId, node.nodeId, targetAccountId, false, prompt, attachment);
        }
    }

    public L1SubmitResult submitNodeOutput(String workspaceId, String nodeId, String rawJsonOrText,
                                           long submittingAccountId, String submittingAccountName,
                                           Collection<String> explicitArtifactIds, boolean chinese) throws IOException {
        sharedSpace.ensureAccountBound(workspaceId, submittingAccountId);
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            WorkflowNode node = requireNodeNoLock(state, nodeId);
            if (!STATUS_RUNNING.equals(node.status) && !STATUS_REWORK.equals(node.status)
                    && !STATUS_READY.equals(node.status)) {
                throw new IOException("Node " + nodeId + " cannot accept submission in state " + node.status);
            }

            List<String> errors = new ArrayList<>();
            String extracted = extractJsonObject(rawJsonOrText);
            JSONObject obj = null;
            if (extracted == null) {
                errors.add(chinese ? "未检测到合法 JSON 输出块" : "No valid JSON object found");
            } else {
                try {
                    obj = new JSONObject(extracted);
                } catch (JSONException ex) {
                    errors.add((chinese ? "JSON 语法错误: " : "JSON error: ") + ex.getMessage());
                }
            }

            if (obj != null) {
                for (String reqField : node.requiredFields) {
                    if (reqField == null || reqField.trim().isEmpty()) continue;
                    Object val = getPropCaseInsensitive(obj, reqField);
                    if (isEmptyJsonValue(val)) {
                        errors.add(chinese
                                ? "缺少必填字段或内容为空：`" + reqField + "`"
                                : "Missing or empty required field: `" + reqField + "`");
                    }
                }
            }

            SharedSpaceStore.WorkspaceManifest manifest = sharedSpace.getManifest(workspaceId);
            LinkedHashSet<String> candidateArtifacts = new LinkedHashSet<>();
            if (explicitArtifactIds != null) {
                for (String id : explicitArtifactIds) {
                    if (id != null && !id.trim().isEmpty()) candidateArtifacts.add(id);
                }
            }
            for (SharedSpaceStore.ArtifactItem item : manifest.items) {
                if (item.sourceAccountId == submittingAccountId
                        && item.createdAtMs >= Math.max(0L, node.claimedAtMs - 2000L)
                        && !item.fileName.toLowerCase(Locale.ROOT).startsWith((node.nodeId + "_output").toLowerCase(Locale.ROOT))) {
                    candidateArtifacts.add(item.id);
                }
            }
            List<String> validArtifacts = new ArrayList<>();
            for (String aid : candidateArtifacts) {
                File f = sharedSpace.getArtifactFile(workspaceId, aid);
                if (f != null && f.isFile() && f.length() > 0L) validArtifacts.add(aid);
            }
            if (validArtifacts.size() < node.minArtifacts) {
                errors.add(chinese
                        ? "产物文件数不足：需要至少 " + node.minArtifacts + " 个有效文件，当前已收录 " + validArtifacts.size() + " 个"
                        : "Insufficient artifacts: need >= " + node.minArtifacts + ", found " + validArtifacts.size());
            }

            long now = System.currentTimeMillis();
            if (!errors.isEmpty()) {
                node.l1Retries++;
                if (node.l1Retries > MAX_L1_INLINE_RETRIES) {
                    node.reworkCount++;
                    node.reworkFeedback = join(errors, "; ");
                    node.status = node.reworkCount > node.maxReworks ? STATUS_FAILED : STATUS_REWORK;
                }
                state.updatedAtMs = now;
                saveStateNoLock(workspaceId, state);
                return new L1SubmitResult(false, node.status, errors,
                        buildL1CorrectionPrompt(node, errors, chinese), Collections.emptyList());
            }

            String prettyJson;
            try {
                prettyJson = obj.toString(2);
            } catch (JSONException ex) {
                prettyJson = extracted;
            }
            SharedSpaceStore.ArtifactItem savedOutput = sharedSpace.addNoteText(
                    workspaceId, prettyJson, submittingAccountId, node.nodeId + "_output", submittingAccountName);
            validArtifacts.add(0, savedOutput.id);

            node.assignedAccountId = submittingAccountId;
            node.outputJson = prettyJson;
            node.outputSummary = extractOutputSummary(obj, node.title);
            node.artifactItemIds = validArtifacts;
            node.l1Retries = 0;
            node.reworkFeedback = "";
            node.leaseExpireAtMs = 0L;

            List<String> unlocked = new ArrayList<>();
            if (node.criticRequired) {
                node.status = STATUS_VERIFYING;
            } else {
                node.status = STATUS_COMMITTED;
                unlocked.addAll(unlockReadyNodesNoLock(state));
            }
            state.updatedAtMs = now;
            saveStateNoLock(workspaceId, state);
            return new L1SubmitResult(true, node.status, Collections.emptyList(), "", unlocked);
        }
    }

    public DispatchPackage buildCriticDispatch(String workspaceId, String nodeId,
                                               long criticAccountId, boolean chinese) throws IOException {
        sharedSpace.ensureAccountBound(workspaceId, criticAccountId);
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            WorkflowNode node = requireNodeNoLock(state, nodeId);
            if (!STATUS_VERIFYING.equals(node.status)) {
                throw new IOException("Node " + nodeId + " is not in VERIFYING state");
            }
            node.criticAccountId = criticAccountId;
            state.updatedAtMs = System.currentTimeMillis();
            saveStateNoLock(workspaceId, state);

            SharedSpaceStore.FeedPayload attachment = null;
            if (!node.artifactItemIds.isEmpty()) {
                try {
                    attachment = sharedSpace.prepareFeedPayload(workspaceId, criticAccountId, node.artifactItemIds, chinese);
                } catch (IOException ignored) {
                }
            }
            StringBuilder criteria = new StringBuilder();
            if (node.acceptanceCriteria.isEmpty()) {
                criteria.append(chinese ? "1. 产出与节点指令一致且可直接交付" : "1. Output matches instructions and is deliverable");
            } else {
                for (int i = 0; i < node.acceptanceCriteria.size(); i++) {
                    if (i > 0) criteria.append('\n');
                    criteria.append(i + 1).append(". ").append(node.acceptanceCriteria.get(i));
                }
            }
            String prompt;
            if (chinese) {
                prompt = "[多账号联合工作流 · L3 异号盲审 Critic]\n"
                        + "项目总目标：" + state.goal + "\n"
                        + "待审节点：" + node.nodeId + " · " + node.title + "\n\n"
                        + "验收标准：\n" + criteria + "\n\n"
                        + "生产者提交的结构化结果（已剥离其推理过程）：\n```json\n" + node.outputJson + "\n```\n"
                        + (attachment != null ? "（已附上全部产物附件 `" + attachment.displayFileName + "`。）\n" : "")
                        + "请输出唯一一个标准 JSON 裁决块：\n```json\n{\"verdict\":\"PASS | REWORK | REPLAN\",\"issues\":[],\"suggestions\":\"\"}\n```";
            } else {
                prompt = "[Multi-Account Workflow · L3 Blind Critic]\n"
                        + "Goal: " + state.goal + "\nNode: " + node.nodeId + " · " + node.title + "\n\n"
                        + "Criteria:\n" + criteria + "\n\nOutput:\n```json\n" + node.outputJson + "\n```\n"
                        + "Return ONE JSON block: {\"verdict\":\"PASS | REWORK | REPLAN\",\"issues\":[],\"suggestions\":\"\"}.";
            }
            return new DispatchPackage(workspaceId, node.nodeId, criticAccountId, true, prompt, attachment);
        }
    }

    public CriticSubmitResult submitCriticVerdict(String workspaceId, String nodeId,
                                                  String rawJsonOrText, boolean chinese) throws IOException {
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            WorkflowNode node = requireNodeNoLock(state, nodeId);
            if (!STATUS_VERIFYING.equals(node.status)) {
                throw new IOException("Node " + nodeId + " is not in VERIFYING state");
            }
            String json = extractJsonObject(rawJsonOrText);
            if (json == null) throw new IOException("Missing verdict JSON block");
            try {
                JSONObject obj = new JSONObject(json);
                Object vObj = getPropCaseInsensitive(obj, "verdict");
                String verdict = vObj instanceof String ? ((String) vObj).trim().toUpperCase(Locale.ROOT) : "";
                if (!"PASS".equals(verdict) && !"REWORK".equals(verdict) && !"REPLAN".equals(verdict)) {
                    throw new IOException("Invalid verdict: " + verdict);
                }
                List<String> issues = readStringArrayCaseInsensitive(obj, "issues");
                Object sugObj = getPropCaseInsensitive(obj, "suggestions");
                String suggestion = sugObj instanceof String ? ((String) sugObj).trim() : "";

                long now = System.currentTimeMillis();
                List<String> unlocked = new ArrayList<>();
                String replanPrompt = "";
                if ("PASS".equals(verdict)) {
                    node.status = STATUS_COMMITTED;
                    node.reworkFeedback = "";
                    unlocked.addAll(unlockReadyNodesNoLock(state));
                } else if ("REWORK".equals(verdict)) {
                    node.reworkCount++;
                    String fb = join(issues, "; ");
                    if (!suggestion.isEmpty()) fb = fb.isEmpty() ? suggestion : (fb + " | " + suggestion);
                    node.reworkFeedback = fb;
                    node.status = node.reworkCount > node.maxReworks ? STATUS_FAILED : STATUS_REWORK;
                } else {
                    String reason = join(issues, "; ");
                    if (!suggestion.isEmpty()) reason = reason.isEmpty() ? suggestion : (reason + " | " + suggestion);
                    node.reworkFeedback = reason;
                    node.status = STATUS_REWORK;
                    state.pendingReplanReason = node.nodeId + ": " + reason;
                    state.updatedAtMs = now;
                    saveStateNoLock(workspaceId, state);
                    replanPrompt = buildReplanPrompt(workspaceId, state.pendingReplanReason, chinese);
                    return new CriticSubmitResult(verdict, node.status, issues, unlocked, replanPrompt);
                }
                state.updatedAtMs = now;
                saveStateNoLock(workspaceId, state);
                return new CriticSubmitResult(verdict, node.status, issues, unlocked, replanPrompt);
            } catch (JSONException ex) {
                throw new IOException("Invalid verdict JSON: " + ex.getMessage(), ex);
            }
        }
    }

    public CircuitBreakerResult tripCapabilityCircuitBreaker(String workspaceId, String nodeId,
                                                             long accountId, String capability,
                                                             long cooldownMs) throws IOException {
        sharedSpace.ensureAccountBound(workspaceId, accountId);
        synchronized (gate) {
            WorkflowState state = requireStateNoLock(workspaceId);
            WorkflowNode node = requireNodeNoLock(state, nodeId);
            String cap = normalizeCapability((capability != null && !capability.trim().isEmpty())
                    ? capability : (node.requiredCaps.isEmpty() ? "writing" : node.requiredCaps.get(0)));
            if (cap.isEmpty()) cap = "writing";

            List<Long> tripped = node.trippedAccountsByCap.get(cap);
            if (tripped == null) {
                tripped = new ArrayList<>();
                node.trippedAccountsByCap.put(cap, tripped);
            }
            if (!tripped.contains(accountId)) tripped.add(accountId);

            long now = System.currentTimeMillis();
            node.leaseExpireAtMs = 0L;

            if (tripped.size() >= 2) {
                node.status = STATUS_REWORK;
                node.reworkFeedback = "毒丸保护：已有 " + tripped.size() + " 个账号在能力 [" + cap + "] 上连续失败，已停止级联熔断，请调整任务或触发重规划";
                state.pendingReplanReason = node.nodeId + ": " + node.reworkFeedback;
                state.updatedAtMs = now;
                saveStateNoLock(workspaceId, state);
                return new CircuitBreakerResult(true, node.status, node.reworkFeedback, 0L);
            }

            AccountCapabilityProfile prof = findProfile(state, accountId);
            if (prof == null) {
                prof = new AccountCapabilityProfile();
                prof.accountId = accountId;
                state.accountProfiles.add(prof);
            }
            prof.capabilityCooldowns.put(cap, now + Math.max(60_000L, cooldownMs));
            node.assignedAccountId = 0L;
            node.status = STATUS_READY;
            state.updatedAtMs = now;
            saveStateNoLock(workspaceId, state);

            AccountRecommendation next = recommendAccountForNode(workspaceId, nodeId, false);
            String msg = "已将账号 #" + accountId + " 的 [" + cap + "] 能力熔断冷却，节点 " + nodeId + " 已退回就绪队列";
            return new CircuitBreakerResult(false, node.status, msg, next.accountId);
        }
    }

    public int recoverExpiredLeases(String workspaceId) {
        synchronized (gate) {
            File wf = tryWorkflowFileNoLock(workspaceId);
            if (wf == null || !wf.isFile()) return 0;
            try {
                WorkflowState state = loadStateNoLock(workspaceId, wf);
                long now = System.currentTimeMillis();
                int count = 0;
                for (WorkflowNode n : state.nodes) {
                    if (STATUS_RUNNING.equals(n.status) && n.leaseExpireAtMs > 0L && now > n.leaseExpireAtMs) {
                        n.status = STATUS_READY;
                        n.assignedAccountId = 0L;
                        n.leaseExpireAtMs = 0L;
                        count++;
                    }
                }
                if (count > 0) {
                    state.updatedAtMs = now;
                    saveStateNoLock(workspaceId, state);
                }
                return count;
            } catch (IOException ignored) {
                return 0;
            }
        }
    }

    public static String rewriteImportedWorkflowJson(String rawWorkflowJson,
                                                     String newWorkspaceId,
                                                     List<Long> newBoundAccountIds,
                                                     Map<String, String> itemIdMap) {
        if (rawWorkflowJson == null || rawWorkflowJson.trim().isEmpty()) return null;
        try {
            String clean = stripBom(rawWorkflowJson);
            WorkflowState state = parseStateJson(clean, newWorkspaceId);
            if (state.schemaVersion != CURRENT_SCHEMA_VERSION) return null;
            state.workspaceId = newWorkspaceId;
            state.plannerAccountId = newBoundAccountIds.isEmpty() ? 0L : newBoundAccountIds.get(0);
            state.accountProfiles.clear();
            for (Long id : newBoundAccountIds) {
                AccountCapabilityProfile p = new AccountCapabilityProfile();
                p.accountId = id;
                p.capabilities.addAll(Arrays.asList("research", "browser", "writing", "code", "image_gen"));
                state.accountProfiles.add(p);
            }
            for (WorkflowNode n : state.nodes) {
                n.assignedAccountId = 0L;
                n.criticAccountId = 0L;
                n.leaseExpireAtMs = 0L;
                n.trippedAccountsByCap.clear();
                if (STATUS_RUNNING.equals(n.status)) n.status = STATUS_READY;
                List<String> remapped = new ArrayList<>();
                for (String oldId : n.artifactItemIds) {
                    String mapped = itemIdMap.get(oldId);
                    if (mapped != null && !mapped.isEmpty()) remapped.add(mapped);
                }
                n.artifactItemIds = remapped;
            }
            state.updatedAtMs = System.currentTimeMillis();
            return serializeState(state);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String normalizeCapability(String raw) {
        if (raw == null) return "";
        String t = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        switch (t) {
            case "research":
            case "deep_research":
            case "analysis":
                return "research";
            case "browser":
            case "web":
            case "search":
            case "browse":
            case "scrape":
                return "browser";
            case "writing":
            case "write":
            case "text":
            case "doc":
            case "summary":
            case "plan":
                return "writing";
            case "code":
            case "coding":
            case "dev":
            case "python":
            case "script":
                return "code";
            case "image_gen":
            case "image":
            case "img":
            case "img_gen":
            case "visual":
            case "draw":
                return "image_gen";
            case "video_gen":
            case "video":
            case "vid":
            case "vid_gen":
                return "video_gen";
            default:
                return t;
        }
    }

    public static String extractJsonObject(String raw) {
        if (raw == null) return null;
        String trimmed = stripBom(raw).trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                new JSONObject(trimmed);
                return trimmed;
            } catch (JSONException ignored) {
            }
        }
        String lastValid = null;
        int idx = 0;
        while (idx < raw.length()) {
            int startFence = raw.indexOf("```", idx);
            if (startFence < 0) break;
            int lineEnd = raw.indexOf('\n', startFence + 3);
            if (lineEnd < 0) break;
            int endFence = raw.indexOf("```", lineEnd + 1);
            if (endFence < 0) break;
            String block = raw.substring(lineEnd + 1, endFence).trim();
            if (block.startsWith("{") && block.endsWith("}")) {
                try {
                    new JSONObject(block);
                    lastValid = block;
                } catch (JSONException ignored) {
                }
            }
            idx = endFence + 3;
        }
        if (lastValid != null) return lastValid;

        for (int end = raw.length() - 1; end >= 0; end--) {
            if (raw.charAt(end) != '}') continue;
            int depth = 0;
            boolean inStr = false;
            for (int start = end; start >= 0; start--) {
                char ch = raw.charAt(start);
                if (inStr) {
                    if (ch == '"' && !isEscapedBackwards(raw, start)) inStr = false;
                    continue;
                }
                if (ch == '"') {
                    inStr = true;
                    continue;
                }
                if (ch == '}') depth++;
                else if (ch == '{') {
                    depth--;
                    if (depth == 0) {
                        String cand = raw.substring(start, end + 1);
                        try {
                            new JSONObject(cand);
                            return cand;
                        } catch (JSONException ignored) {
                        }
                        break;
                    }
                }
            }
        }
        return null;
    }

    // ===== 内部辅助 =====

    private static boolean isEscapedBackwards(String s, int idx) {
        int c = 0;
        for (int i = idx - 1; i >= 0 && s.charAt(i) == '\\'; i--) c++;
        return (c % 2) == 1;
    }

    private static List<WorkflowNode> parseDagNodes(String rawTextOrJson, int graphVersion) throws IOException {
        String json = extractJsonObject(rawTextOrJson);
        if (json == null) throw new IOException("No valid DAG JSON found");
        try {
            JSONObject root = new JSONObject(json);
            Object arrObj = getPropCaseInsensitive(root, "nodes");
            if (!(arrObj instanceof JSONArray)) throw new IOException("DAG JSON missing `nodes` array");
            JSONArray arr = (JSONArray) arrObj;
            List<WorkflowNode> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject el = arr.optJSONObject(i);
                if (el == null) continue;
                String nodeId = readFirstString(el, "node_id", "nodeId", "id");
                if (nodeId == null || nodeId.trim().isEmpty()) throw new IOException("Node missing node_id");
                nodeId = nodeId.trim();
                if (!seen.add(nodeId)) throw new IOException("Duplicate node_id: " + nodeId);

                WorkflowNode n = new WorkflowNode();
                n.nodeId = nodeId;
                String title = readFirstString(el, "title", "name");
                n.title = (title == null || title.trim().isEmpty()) ? nodeId : title.trim();
                n.deps = readFirstStringArray(el, "deps", "dependencies");
                LinkedHashSet<String> caps = new LinkedHashSet<>();
                for (String c : readFirstStringArray(el, "required_caps", "requiredCaps", "caps")) {
                    String nc = normalizeCapability(c);
                    if (!nc.isEmpty()) caps.add(nc);
                }
                n.requiredCaps = new ArrayList<>(caps);
                n.requiredFields = readFirstStringArray(el, "required_fields", "requiredFields");
                if (n.requiredFields.isEmpty()) {
                    Object schemaObj = getPropCaseInsensitive(el, "output_schema");
                    if (schemaObj instanceof JSONObject) {
                        n.requiredFields = readStringArrayCaseInsensitive((JSONObject) schemaObj, "required");
                    }
                }
                n.acceptanceCriteria = readFirstStringArray(el, "acceptance_criteria", "acceptanceCriteria", "rubric");
                String inst = readFirstString(el, "instructions", "description", "prompt");
                n.instructions = (inst == null || inst.trim().isEmpty()) ? n.title : inst.trim();
                n.minArtifacts = Math.max(0, readFirstInt(el, 0, "min_artifacts", "minArtifacts"));
                n.criticRequired = readFirstBool(el, false, "critic_required", "criticRequired");
                n.status = STATUS_PENDING;
                n.graphVersion = graphVersion;
                out.add(n);
            }
            if (out.isEmpty()) throw new IOException("DAG must contain at least 1 node");
            if (out.size() > MAX_NODES_PER_DAG) throw new IOException("DAG exceeds max node limit");
            return out;
        } catch (JSONException ex) {
            throw new IOException("Invalid DAG JSON: " + ex.getMessage(), ex);
        }
    }

    private static void validateDagAcyclicAndRefs(List<WorkflowNode> nodes, Set<String> preservedCommitted) throws IOException {
        Set<String> allIds = new HashSet<>();
        Map<String, WorkflowNode> map = new HashMap<>();
        for (WorkflowNode n : nodes) {
            allIds.add(n.nodeId);
            map.put(n.nodeId, n);
        }
        if (preservedCommitted != null) allIds.addAll(preservedCommitted);

        for (WorkflowNode n : nodes) {
            for (String dep : n.deps) {
                if (dep.equals(n.nodeId)) throw new IOException("Self dependency on " + n.nodeId);
                if (!allIds.contains(dep)) throw new IOException("Missing dependency `" + dep + "` on " + n.nodeId);
            }
        }
        Map<String, Integer> color = new HashMap<>();
        for (WorkflowNode n : nodes) {
            if (hasCycleDfs(n.nodeId, map, color)) {
                throw new IOException("Cycle detected involving node " + n.nodeId);
            }
        }
    }

    private static boolean hasCycleDfs(String id, Map<String, WorkflowNode> map, Map<String, Integer> color) {
        WorkflowNode cur = map.get(id);
        if (cur == null) return false;
        Integer st = color.get(id);
        if (st != null && st == 1) return true;
        if (st != null && st == 2) return false;
        color.put(id, 1);
        for (String dep : cur.deps) {
            if (hasCycleDfs(dep, map, color)) return true;
        }
        color.put(id, 2);
        return false;
    }

    private static List<String> unlockReadyNodesNoLock(WorkflowState state) {
        Set<String> committed = new HashSet<>();
        for (WorkflowNode n : state.nodes) {
            if (STATUS_COMMITTED.equals(n.status)) committed.add(n.nodeId);
        }
        List<String> unlocked = new ArrayList<>();
        for (WorkflowNode n : state.nodes) {
            if (!STATUS_PENDING.equals(n.status)) continue;
            boolean ok = true;
            for (String d : n.deps) {
                if (!committed.contains(d)) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                n.status = STATUS_READY;
                unlocked.add(n.nodeId);
            }
        }
        return unlocked;
    }

    private static boolean accountSupportsCaps(AccountCapabilityProfile prof, List<String> reqCaps, long now) {
        if (reqCaps.isEmpty()) return true;
        if (prof == null) return false;
        for (String cap : reqCaps) {
            boolean has = false;
            for (String owned : prof.capabilities) {
                if (cap.equalsIgnoreCase(owned)) {
                    has = true;
                    break;
                }
            }
            if (!has) return false;
            Long until = prof.capabilityCooldowns.get(cap);
            if (until != null && until > now) return false;
        }
        return true;
    }

    private static int countActiveLoadNoLock(WorkflowState state, long accountId) {
        int c = 0;
        for (WorkflowNode n : state.nodes) {
            if ((STATUS_RUNNING.equals(n.status) && n.assignedAccountId == accountId)
                    || (STATUS_VERIFYING.equals(n.status) && n.criticAccountId == accountId)) {
                c++;
            }
        }
        return c;
    }

    private static int countActiveCooldownsNoLock(WorkflowState state, long accountId, long now) {
        AccountCapabilityProfile prof = findProfile(state, accountId);
        if (prof == null) return 0;
        int c = 0;
        for (Long until : prof.capabilityCooldowns.values()) {
            if (until != null && until > now) c++;
        }
        return c;
    }

    private static AccountCapabilityProfile findProfile(WorkflowState state, long accountId) {
        for (AccountCapabilityProfile p : state.accountProfiles) {
            if (p.accountId == accountId) return p;
        }
        return null;
    }

    private static WorkflowNode findNode(WorkflowState state, String nodeId) {
        for (WorkflowNode n : state.nodes) {
            if (nodeId.equals(n.nodeId)) return n;
        }
        return null;
    }

    private static WorkflowNode requireNodeNoLock(WorkflowState state, String nodeId) throws IOException {
        WorkflowNode n = findNode(state, nodeId);
        if (n == null) throw new IOException("Node not found: " + nodeId);
        return n;
    }

    private static String buildExecutionEnvelopePrompt(WorkflowState state, WorkflowNode node,
                                                       String upstreamBrief, SharedSpaceStore.FeedPayload attachment,
                                                       boolean chinese) {
        StringBuilder fields = new StringBuilder();
        if (node.requiredFields.isEmpty()) {
            fields.append("\"summary\": \"...\"");
        } else {
            for (int i = 0; i < node.requiredFields.size(); i++) {
                if (i > 0) fields.append(",\n  ");
                fields.append('"').append(node.requiredFields.get(i)).append("\": \"...\"");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("[BB_TASK] node_id=").append(node.nodeId).append("; attempt=").append(node.attempt)
                .append("; graph_v=").append(state.graphVersion).append('\n');
        if (chinese) {
            sb.append("项目总目标：").append(state.goal).append('\n');
            sb.append("当前节点：").append(node.nodeId).append(" · ").append(node.title).append('\n');
            sb.append("任务指令：").append(node.instructions).append('\n');
            if (!upstreamBrief.isEmpty()) sb.append("\n上游已固化成果摘要：\n").append(upstreamBrief);
            if (attachment != null) {
                sb.append("已附上游产物附件 `").append(attachment.displayFileName).append('`')
                        .append(attachment.bundleZip ? "（请先解压并阅读 manifest.json / README_HANDOFF.txt）。\n" : "。\n");
            }
            if (!node.reworkFeedback.isEmpty()) {
                sb.append("\n⚠ 上一轮打回意见（必须逐项修复）：").append(node.reworkFeedback).append('\n');
            }
            if (node.minArtifacts > 0) {
                sb.append("产物要求：至少产出可供下载的 ").append(node.minArtifacts).append(" 个文件。\n");
            }
            sb.append("\n完成后请在末尾输出唯一一个标准 JSON 交付块：\n```json\n{\n  \"node_id\": \"")
                    .append(node.nodeId).append("\",\n  ").append(fields).append("\n}\n```");
        } else {
            sb.append("Goal: ").append(state.goal).append('\n');
            sb.append("Node: ").append(node.nodeId).append(" · ").append(node.title).append('\n');
            sb.append("Instructions: ").append(node.instructions).append('\n');
            if (!upstreamBrief.isEmpty()) sb.append("\nUpstream:\n").append(upstreamBrief);
            if (attachment != null) sb.append("Attached: `").append(attachment.displayFileName).append("`.\n");
            if (!node.reworkFeedback.isEmpty()) sb.append("Rework Feedback: ").append(node.reworkFeedback).append('\n');
            sb.append("\nEnd with ONE strict JSON block:\n```json\n{\n  \"node_id\": \"")
                    .append(node.nodeId).append("\",\n  ").append(fields).append("\n}\n```");
        }
        return sb.toString();
    }

    private static String buildL1CorrectionPrompt(WorkflowNode node, List<String> errors, boolean chinese) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < errors.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(i + 1).append(". ").append(errors.get(i));
        }
        if (chinese) {
            return "[L1 契约校验未通过 · " + node.nodeId + "]\n存在以下缺口：\n" + sb + "\n请在当前对话内补全并重新输出合法 JSON 交付块。";
        }
        return "[L1 Check Failed · " + node.nodeId + "]\nIssues:\n" + sb + "\nPlease fix and output a valid JSON result block.";
    }

    private static String extractOutputSummary(JSONObject obj, String fallback) {
        Object s = getPropCaseInsensitive(obj, "summary");
        if (s instanceof String && !((String) s).trim().isEmpty()) {
            return SharedSpaceStore.summarizeText((String) s, 100);
        }
        String raw = SharedSpaceStore.summarizeText(obj.toString(), 100);
        return raw.isEmpty() ? fallback : raw;
    }

    private static Object getPropCaseInsensitive(JSONObject obj, String key) {
        if (obj.has(key)) return obj.opt(key);
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (k.equalsIgnoreCase(key)) return obj.opt(k);
        }
        return null;
    }

    private static boolean isEmptyJsonValue(Object val) {
        if (val == null || val == JSONObject.NULL) return true;
        if (val instanceof String) return ((String) val).trim().isEmpty();
        if (val instanceof JSONArray) return ((JSONArray) val).length() == 0;
        return false;
    }

    private static String readFirstString(JSONObject obj, String... names) {
        for (String n : names) {
            Object v = getPropCaseInsensitive(obj, n);
            if (v instanceof String) return (String) v;
        }
        return null;
    }

    private static int readFirstInt(JSONObject obj, int fallback, String... names) {
        for (String n : names) {
            Object v = getPropCaseInsensitive(obj, n);
            if (v instanceof Number) return ((Number) v).intValue();
        }
        return fallback;
    }

    private static boolean readFirstBool(JSONObject obj, boolean fallback, String... names) {
        for (String n : names) {
            Object v = getPropCaseInsensitive(obj, n);
            if (v instanceof Boolean) return (Boolean) v;
        }
        return fallback;
    }

    private static List<String> readFirstStringArray(JSONObject obj, String... names) {
        for (String n : names) {
            Object v = getPropCaseInsensitive(obj, n);
            if (v instanceof JSONArray) return jsonArrayToStrings((JSONArray) v);
        }
        return new ArrayList<>();
    }

    private static List<String> readStringArrayCaseInsensitive(JSONObject obj, String name) {
        Object v = getPropCaseInsensitive(obj, name);
        return v instanceof JSONArray ? jsonArrayToStrings((JSONArray) v) : new ArrayList<>();
    }

    private static List<String> jsonArrayToStrings(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private File tryWorkflowFileNoLock(String workspaceId) {
        try {
            return new File(sharedSpace.getWorkspaceDirectory(workspaceId), "workflow.json");
        } catch (IOException e) {
            return null;
        }
    }

    private WorkflowState requireStateNoLock(String workspaceId) throws IOException {
        File f = tryWorkflowFileNoLock(workspaceId);
        if (f == null || !f.isFile()) throw new IOException("Workflow not initialized");
        return loadStateNoLock(workspaceId, f);
    }

    private static WorkflowState loadStateNoLock(String workspaceId, File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return parseStateJson(stripBom(new String(out.toByteArray(), StandardCharsets.UTF_8)), workspaceId);
    }

    private static WorkflowState parseStateJson(String json, String workspaceId) throws IOException {
        try {
            JSONObject obj = new JSONObject(json);
            WorkflowState s = new WorkflowState();
            s.schemaVersion = obj.optInt("schemaVersion", CURRENT_SCHEMA_VERSION);
            s.workspaceId = workspaceId;
            s.goal = obj.optString("goal", "");
            s.plannerAccountId = obj.optLong("plannerAccountId", 0L);
            s.graphVersion = obj.optInt("graphVersion", 1);
            s.replanCount = obj.optInt("replanCount", 0);
            s.maxReplans = obj.optInt("maxReplans", 3);
            s.pendingReplanReason = obj.optString("pendingReplanReason", "");
            s.createdAtMs = obj.optLong("createdAtMs", 0L);
            s.updatedAtMs = obj.optLong("updatedAtMs", 0L);

            JSONArray profs = obj.optJSONArray("accountProfiles");
            if (profs != null) {
                for (int i = 0; i < profs.length(); i++) {
                    JSONObject p = profs.optJSONObject(i);
                    if (p == null) continue;
                    AccountCapabilityProfile ap = new AccountCapabilityProfile();
                    ap.accountId = p.optLong("accountId", 0L);
                    ap.capabilities = jsonArrayToStrings(p.optJSONArray("capabilities"));
                    JSONObject cds = p.optJSONObject("capabilityCooldowns");
                    if (cds != null) {
                        Iterator<String> it = cds.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            ap.capabilityCooldowns.put(k, cds.optLong(k, 0L));
                        }
                    }
                    s.accountProfiles.add(ap);
                }
            }
            JSONArray nodes = obj.optJSONArray("nodes");
            if (nodes != null) {
                for (int i = 0; i < nodes.length(); i++) {
                    JSONObject no = nodes.optJSONObject(i);
                    if (no == null) continue;
                    WorkflowNode n = new WorkflowNode();
                    n.nodeId = no.optString("nodeId", "");
                    n.title = no.optString("title", n.nodeId);
                    n.deps = jsonArrayToStrings(no.optJSONArray("deps"));
                    n.requiredCaps = jsonArrayToStrings(no.optJSONArray("requiredCaps"));
                    n.instructions = no.optString("instructions", "");
                    n.requiredFields = jsonArrayToStrings(no.optJSONArray("requiredFields"));
                    n.acceptanceCriteria = jsonArrayToStrings(no.optJSONArray("acceptanceCriteria"));
                    n.minArtifacts = no.optInt("minArtifacts", 0);
                    n.criticRequired = no.optBoolean("criticRequired", false);
                    n.status = no.optString("status", STATUS_PENDING);
                    n.assignedAccountId = no.optLong("assignedAccountId", 0L);
                    n.criticAccountId = no.optLong("criticAccountId", 0L);
                    n.attempt = no.optInt("attempt", 0);
                    n.l1Retries = no.optInt("l1Retries", 0);
                    n.reworkCount = no.optInt("reworkCount", 0);
                    n.maxReworks = no.optInt("maxReworks", 3);
                    n.claimedAtMs = no.optLong("claimedAtMs", 0L);
                    n.leaseExpireAtMs = no.optLong("leaseExpireAtMs", 0L);
                    n.graphVersion = no.optInt("graphVersion", 1);
                    n.outputJson = no.optString("outputJson", "");
                    n.outputSummary = no.optString("outputSummary", "");
                    n.artifactItemIds = jsonArrayToStrings(no.optJSONArray("artifactItemIds"));
                    n.reworkFeedback = no.optString("reworkFeedback", "");
                    JSONObject tripped = no.optJSONObject("trippedAccountsByCap");
                    if (tripped != null) {
                        Iterator<String> it = tripped.keys();
                        while (it.hasNext()) {
                            String cap = it.next();
                            JSONArray a = tripped.optJSONArray(cap);
                            List<Long> ids = new ArrayList<>();
                            if (a != null) {
                                for (int j = 0; j < a.length(); j++) ids.add(a.optLong(j, 0L));
                            }
                            n.trippedAccountsByCap.put(cap, ids);
                        }
                    }
                    s.nodes.add(n);
                }
            }
            return s;
        } catch (JSONException ex) {
            throw new IOException("Invalid workflow.json: " + ex.getMessage(), ex);
        }
    }

    private static String serializeState(WorkflowState s) throws IOException {
        try {
            JSONObject root = new JSONObject();
            root.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            root.put("workspaceId", s.workspaceId);
            root.put("goal", s.goal);
            root.put("plannerAccountId", s.plannerAccountId);
            root.put("graphVersion", s.graphVersion);
            root.put("replanCount", s.replanCount);
            root.put("maxReplans", s.maxReplans);
            root.put("pendingReplanReason", s.pendingReplanReason);
            root.put("createdAtMs", s.createdAtMs);
            root.put("updatedAtMs", s.updatedAtMs);

            JSONArray profs = new JSONArray();
            for (AccountCapabilityProfile ap : s.accountProfiles) {
                JSONObject po = new JSONObject();
                po.put("accountId", ap.accountId);
                po.put("capabilities", new JSONArray(ap.capabilities));
                JSONObject cds = new JSONObject();
                for (Map.Entry<String, Long> kv : ap.capabilityCooldowns.entrySet()) {
                    cds.put(kv.getKey(), kv.getValue());
                }
                po.put("capabilityCooldowns", cds);
                profs.put(po);
            }
            root.put("accountProfiles", profs);

            JSONArray nodes = new JSONArray();
            for (WorkflowNode n : s.nodes) {
                JSONObject no = new JSONObject();
                no.put("nodeId", n.nodeId);
                no.put("title", n.title);
                no.put("deps", new JSONArray(n.deps));
                no.put("requiredCaps", new JSONArray(n.requiredCaps));
                no.put("instructions", n.instructions);
                no.put("requiredFields", new JSONArray(n.requiredFields));
                no.put("acceptanceCriteria", new JSONArray(n.acceptanceCriteria));
                no.put("minArtifacts", n.minArtifacts);
                no.put("criticRequired", n.criticRequired);
                no.put("status", n.status);
                no.put("assignedAccountId", n.assignedAccountId);
                no.put("criticAccountId", n.criticAccountId);
                no.put("attempt", n.attempt);
                no.put("l1Retries", n.l1Retries);
                no.put("reworkCount", n.reworkCount);
                no.put("maxReworks", n.maxReworks);
                no.put("claimedAtMs", n.claimedAtMs);
                no.put("leaseExpireAtMs", n.leaseExpireAtMs);
                no.put("graphVersion", n.graphVersion);
                no.put("outputJson", n.outputJson);
                no.put("outputSummary", n.outputSummary);
                no.put("artifactItemIds", new JSONArray(n.artifactItemIds));
                no.put("reworkFeedback", n.reworkFeedback);
                JSONObject tripped = new JSONObject();
                for (Map.Entry<String, List<Long>> kv : n.trippedAccountsByCap.entrySet()) {
                    JSONArray arr = new JSONArray();
                    for (Long id : kv.getValue()) arr.put(id.longValue());
                    tripped.put(kv.getKey(), arr);
                }
                no.put("trippedAccountsByCap", tripped);
                nodes.put(no);
            }
            root.put("nodes", nodes);
            return root.toString(2);
        } catch (JSONException ex) {
            throw new IOException("Failed to serialize workflow.json", ex);
        }
    }

    private void saveStateNoLock(String workspaceId, WorkflowState state) throws IOException {
        File dir = sharedSpace.getWorkspaceDirectory(workspaceId);
        File target = new File(dir, "workflow.json");
        File tmp = new File(dir, "workflow.json.tmp." + randomHex(4));
        byte[] bytes = serializeState(state).getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.flush();
        } catch (IOException ex) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw ex;
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            if (target.exists()) target.delete();
            if (!tmp.renameTo(target)) throw new IOException("Failed to save workflow.json");
        }
    }

    private static String stripBom(String s) {
        if (s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF') return s.substring(1);
        return s;
    }

    private static String join(Collection<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String it : items) {
            if (!first) sb.append(sep);
            sb.append(it);
            first = false;
        }
        return sb.toString();
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RNG.nextBytes(bytes);
        char[] out = new char[byteCount * 2];
        for (int i = 0; i < byteCount; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }
}
