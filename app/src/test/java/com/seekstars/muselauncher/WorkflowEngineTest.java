package com.seekstars.muselauncher;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class WorkflowEngineTest {

    private File tempDir;
    private SharedSpaceStore shared;
    private WorkflowEngine engine;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("muse_wf_android_test_").toFile();
        shared = new SharedSpaceStore(tempDir);
        engine = new WorkflowEngine(shared);
    }

    @After
    public void tearDown() {
        deleteRec(tempDir);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRec(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    @Test
    public void compileDag_RejectsCycleAndUnlocksRoots() throws IOException {
        SharedSpaceStore.WorkspaceInfo ws = shared.createWorkspace("调研", Arrays.asList(1L, 2L), null);
        engine.initWorkflow(ws.id, "竞品分析", 1L, null);

        try {
            engine.compileDagFromJson(ws.id,
                    "{\"nodes\":[{\"node_id\":\"A\",\"deps\":[\"B\"]},{\"node_id\":\"B\",\"deps\":[\"A\"]}]}");
            fail("Expected cycle error");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Cycle"));
        }

        String reply = "规划如下：\n```json\n{\"nodes\":["
                + "{\"node_id\":\"N-01\",\"title\":\"检索\",\"deps\":[],\"required_caps\":[\"browser\"],\"required_fields\":[\"summary\"]},"
                + "{\"node_id\":\"N-02\",\"title\":\"汇总\",\"deps\":[\"N-01\"],\"required_caps\":[\"writing\"],\"required_fields\":[\"summary\"],\"critic_required\":true}"
                + "]}\n```";
        WorkflowEngine.WorkflowState st = engine.compileDagFromJson(ws.id, reply);
        assertEquals(2, st.nodes.size());
        assertEquals(WorkflowEngine.STATUS_READY, st.nodes.get(0).status);
        assertEquals(WorkflowEngine.STATUS_PENDING, st.nodes.get(1).status);
    }

    @Test
    public void endToEnd_L1Unlock_BlindCritic_AndSubDagHotPatch() throws IOException {
        Map<Long, String> names = new HashMap<>();
        names.put(1L, "主力号");
        names.put(2L, "生图号");
        names.put(3L, "审查号");
        SharedSpaceStore.WorkspaceInfo ws = shared.createWorkspace("全流程", Arrays.asList(1L, 2L, 3L), names);
        Map<Long, List<String>> caps = new HashMap<>();
        caps.put(1L, Arrays.asList("browser", "research", "writing"));
        caps.put(2L, Arrays.asList("image_gen", "writing"));
        caps.put(3L, Arrays.asList("research", "writing"));
        engine.initWorkflow(ws.id, "调研与生图", 1L, caps);

        engine.compileDagFromJson(ws.id, "{\"nodes\":["
                + "{\"node_id\":\"N-01\",\"title\":\"采集\",\"deps\":[],\"required_caps\":[\"browser\"],\"required_fields\":[\"summary\"]},"
                + "{\"node_id\":\"N-02\",\"title\":\"生图\",\"deps\":[\"N-01\"],\"required_caps\":[\"image_gen\"],\"required_fields\":[\"summary\"],\"min_artifacts\":1,\"critic_required\":true}"
                + "]}");

        WorkflowEngine.AccountRecommendation r1 = engine.recommendAccountForNode(ws.id, "N-01", false);
        assertEquals(1L, r1.accountId);
        engine.claimAndBuildDispatch(ws.id, "N-01", 1L, true);

        WorkflowEngine.L1SubmitResult bad = engine.submitNodeOutput(ws.id, "N-01", "{\"x\":1}", 1L, "主力号", null, true);
        assertFalse(bad.passed);
        assertTrue(bad.correctionPrompt.contains("summary"));

        WorkflowEngine.L1SubmitResult ok = engine.submitNodeOutput(ws.id, "N-01", "{\"summary\":\"采集完成\"}", 1L, "主力号", null, true);
        assertTrue(ok.passed);
        assertEquals(WorkflowEngine.STATUS_COMMITTED, ok.newStatus);
        assertTrue(ok.unlockedNodeIds.contains("N-02"));

        WorkflowEngine.AccountRecommendation r2 = engine.recommendAccountForNode(ws.id, "N-02", false);
        assertEquals(2L, r2.accountId);
        WorkflowEngine.DispatchPackage pkg2 = engine.claimAndBuildDispatch(ws.id, "N-02", 2L, true);
        assertNotNull(pkg2.attachment);

        File img = new File(tempDir, "cover.png");
        Files.write(img.toPath(), new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 1, 2});
        shared.addFile(ws.id, img, 2L, "生图号", null, null);
        WorkflowEngine.L1SubmitResult sub2 = engine.submitNodeOutput(ws.id, "N-02", "{\"summary\":\"已生图\"}", 2L, "生图号", null, true);
        assertTrue(sub2.passed);
        assertEquals(WorkflowEngine.STATUS_VERIFYING, sub2.newStatus);

        WorkflowEngine.AccountRecommendation rc = engine.recommendAccountForNode(ws.id, "N-02", true);
        assertNotEquals(2L, rc.accountId);
        engine.buildCriticDispatch(ws.id, "N-02", rc.accountId, true);

        WorkflowEngine.CriticSubmitResult replan = engine.submitCriticVerdict(
                ws.id, "N-02", "{\"verdict\":\"REPLAN\",\"issues\":[\"拆分两步\"]}", true);
        assertEquals("REPLAN", replan.verdict);
        assertTrue(replan.replanPrompt.contains("N-01"));

        WorkflowEngine.WorkflowState patched = engine.hotPatchSubDag(ws.id,
                "{\"nodes\":[{\"node_id\":\"N-02A\",\"title\":\"线稿\",\"deps\":[\"N-01\"],\"required_fields\":[\"summary\"]}]}");
        assertEquals(2, patched.graphVersion);
        assertEquals(WorkflowEngine.STATUS_COMMITTED, patched.nodes.get(0).status);
        assertEquals(WorkflowEngine.STATUS_READY, patched.nodes.get(1).status);
    }

    @Test
    public void circuitBreakerStopsPoisonPillCascade() throws IOException {
        SharedSpaceStore.WorkspaceInfo ws = shared.createWorkspace("熔断", Arrays.asList(1L, 2L, 3L), null);
        Map<Long, List<String>> caps = new HashMap<>();
        caps.put(1L, Arrays.asList("image_gen", "writing"));
        caps.put(2L, Arrays.asList("image_gen", "writing"));
        caps.put(3L, Arrays.asList("image_gen", "writing"));
        engine.initWorkflow(ws.id, "生图", 1L, caps);
        engine.compileDagFromJson(ws.id, "{\"nodes\":[{\"node_id\":\"N-01\",\"title\":\"图\",\"deps\":[],\"required_caps\":[\"image_gen\"]}]}");

        engine.claimAndBuildDispatch(ws.id, "N-01", 1L, true);
        WorkflowEngine.CircuitBreakerResult t1 = engine.tripCapabilityCircuitBreaker(ws.id, "N-01", 1L, "image_gen", WorkflowEngine.DEFAULT_COOLDOWN_MS);
        assertFalse(t1.poisonPillDetected);
        assertEquals(WorkflowEngine.STATUS_READY, t1.newStatus);
        assertNotEquals(1L, t1.recommendedNextAccountId);

        engine.claimAndBuildDispatch(ws.id, "N-01", t1.recommendedNextAccountId, true);
        WorkflowEngine.CircuitBreakerResult t2 = engine.tripCapabilityCircuitBreaker(ws.id, "N-01", t1.recommendedNextAccountId, "image_gen", WorkflowEngine.DEFAULT_COOLDOWN_MS);
        assertTrue(t2.poisonPillDetected);
        assertEquals(WorkflowEngine.STATUS_REWORK, t2.newStatus);
    }

    @Test
    public void archiveExportImportPreservesWorkflowAndRemapsArtifacts() throws IOException {
        SharedSpaceStore.WorkspaceInfo ws = shared.createWorkspace("跨端工作流", Arrays.asList(1L, 2L), null);
        engine.initWorkflow(ws.id, "跨端目标", 1L, null);
        engine.compileDagFromJson(ws.id, "{\"nodes\":[{\"node_id\":\"N-01\",\"title\":\"一\",\"deps\":[],\"required_fields\":[\"summary\"]},{\"node_id\":\"N-02\",\"title\":\"二\",\"deps\":[\"N-01\"],\"required_fields\":[\"summary\"]}]}");
        engine.claimAndBuildDispatch(ws.id, "N-01", 1L, true);
        engine.submitNodeOutput(ws.id, "N-01", "{\"summary\":\"完成一\"}", 1L, "Muse 1", null, true);

        File zip = new File(tempDir, "wf.musespace.zip");
        shared.exportWorkspaceArchive(ws.id, zip);

        SharedSpaceStore s2 = new SharedSpaceStore(new File(tempDir, "s2"));
        WorkflowEngine e2 = new WorkflowEngine(s2);
        SharedSpaceStore.WorkspaceInfo imp = s2.importWorkspaceArchive(zip, Arrays.asList(8L, 9L), null, null);
        WorkflowEngine.WorkflowState wf2 = e2.getWorkflow(imp.id);
        assertNotNull(wf2);
        assertEquals("跨端目标", wf2.goal);
        assertEquals(WorkflowEngine.STATUS_COMMITTED, wf2.nodes.get(0).status);
        assertEquals(WorkflowEngine.STATUS_READY, wf2.nodes.get(1).status);
        assertEquals(1, wf2.nodes.get(0).artifactItemIds.size());
        assertNotNull(s2.getArtifactFile(imp.id, wf2.nodes.get(0).artifactItemIds.get(0)));
    }
}
