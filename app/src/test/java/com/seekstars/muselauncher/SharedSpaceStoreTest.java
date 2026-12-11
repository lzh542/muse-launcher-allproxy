package com.seekstars.muselauncher;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class SharedSpaceStoreTest {

    private File tempDir;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("muse_shared_android_test_").toFile();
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
    public void freshStoreHasNoDefaultAndCreateRequiresBoundAccounts() throws IOException {
        SharedSpaceStore store = new SharedSpaceStore(tempDir);
        assertTrue(store.listWorkspaces().isEmpty());
        assertNull(store.getActiveWorkspaceId());

        try {
            store.createWorkspace("空项目", Collections.emptyList(), null);
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
        }

        Map<Long, String> names = new HashMap<>();
        names.put(1L, "主力号");
        names.put(3L, "生图号");
        SharedSpaceStore.WorkspaceInfo ws = store.createWorkspace("调研项目", Arrays.asList(3L, 1L, 3L), names);
        assertEquals(Arrays.asList(1L, 3L), ws.boundAccountIds);
        assertEquals(Arrays.asList("主力号", "生图号"), ws.boundAccountNames);
        assertTrue(store.isAccountBound(ws.id, 1L));
        assertTrue(store.isAccountBound(ws.id, 3L));
        assertFalse(store.isAccountBound(ws.id, 2L));
    }

    @Test
    public void boundAccountsEnforcedOnWriteAndFeed() throws IOException {
        SharedSpaceStore store = new SharedSpaceStore(tempDir);
        Map<Long, String> names = new HashMap<>();
        names.put(1L, "Muse 1");
        names.put(2L, "Muse 2");
        SharedSpaceStore.WorkspaceInfo ws = store.createWorkspace("隔离项目", Arrays.asList(1L, 2L), names);

        SharedSpaceStore.ArtifactItem note = store.addNoteText(
                ws.id, "# 调研结论\nA 比 B 快 2 倍", 1L, "research", "Muse 1");
        assertEquals("note", note.kind);

        SharedSpaceStore.ArtifactItem json = store.addNoteText(
                ws.id, "{\"node\":\"N-01\",\"done\":true}", 2L, "dag", "Muse 2");
        assertEquals("json", json.kind);

        try {
            store.addNoteText(ws.id, "leak", 9L, "bad", "Muse 9");
            fail("Expected SecurityException for unbound account write");
        } catch (SecurityException expected) {
        }

        try {
            store.prepareFeedPayload(ws.id, 9L, null, true);
            fail("Expected SecurityException for unbound account feed");
        } catch (SecurityException expected) {
        }

        SharedSpaceStore reloaded = new SharedSpaceStore(tempDir);
        SharedSpaceStore.WorkspaceManifest manifest = reloaded.getManifest(ws.id);
        assertEquals(Arrays.asList(1L, 2L), manifest.boundAccountIds);
        assertEquals(2, manifest.items.size());
    }

    @Test
    public void prepareFeedPayload_SingleDirectAndMultiZipBundle() throws IOException {
        SharedSpaceStore store = new SharedSpaceStore(tempDir);
        Map<Long, String> names = new HashMap<>();
        names.put(1L, "账号A");
        names.put(2L, "账号B");
        SharedSpaceStore.WorkspaceInfo ws = store.createWorkspace("设计项目", Arrays.asList(1L, 2L), names);

        File img = new File(tempDir, "draft_banner.png");
        Files.write(img.toPath(), new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 1, 2, 3});

        SharedSpaceStore.ArtifactItem i1 = store.addFile(ws.id, img, 1L, "账号A", null, null);
        SharedSpaceStore.ArtifactItem i2 = store.addNoteText(ws.id, "设计说明正文", 2L, "design_spec", "账号B");

        SharedSpaceStore.FeedPayload single = store.prepareFeedPayload(
                ws.id, 2L, Collections.singletonList(i1.id), true);
        assertFalse(single.bundleZip);
        assertEquals("draft_banner.png", single.displayFileName);
        assertTrue(single.file.isFile());

        SharedSpaceStore.FeedPayload multi = store.prepareFeedPayload(
                ws.id, 1L, Arrays.asList(i1.id, i2.id), false);
        assertTrue(multi.bundleZip);
        assertEquals(2, multi.itemCount);

        try (ZipFile zf = new ZipFile(multi.file)) {
            Set<String> entryNames = new HashSet<>();
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) entryNames.add(en.nextElement().getName());
            assertTrue(entryNames.contains("manifest.json"));
            assertTrue(entryNames.contains("README_HANDOFF.txt"));
            assertTrue(entryNames.contains("files/draft_banner.png"));
            assertTrue(entryNames.contains("files/design_spec.md"));
        }
    }

    @Test
    public void exportAndImportArchive_RequiresLocalBoundAccounts() throws IOException {
        SharedSpaceStore a = new SharedSpaceStore(new File(tempDir, "a"));
        SharedSpaceStore.WorkspaceInfo ws = a.createWorkspace("跨端同步测试", Collections.singletonList(1L), null);
        a.addNoteText(ws.id, "hello from android", 1L, "hello", "Muse 1");

        File archive = new File(tempDir, "sync.musespace.zip");
        a.exportWorkspaceArchive(ws.id, archive);
        assertTrue(archive.isFile());

        SharedSpaceStore b = new SharedSpaceStore(new File(tempDir, "b"));
        try {
            b.importWorkspaceArchive(archive, Collections.emptyList(), null, null);
            fail("Expected IllegalArgumentException for empty bound accounts");
        } catch (IllegalArgumentException expected) {
        }

        SharedSpaceStore.WorkspaceInfo imported = b.importWorkspaceArchive(archive, Arrays.asList(5L, 7L), null, null);
        assertEquals("跨端同步测试", imported.name);
        assertEquals(Arrays.asList(5L, 7L), imported.boundAccountIds);
        assertFalse(b.isAccountBound(imported.id, 1L));
        assertTrue(b.isAccountBound(imported.id, 5L));

        SharedSpaceStore.ArtifactItem item = b.getManifest(imported.id).items.get(0);
        File file = b.getArtifactFile(imported.id, item.id);
        assertNotNull(file);
        assertEquals("hello from android", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void importRejectsZipSlipTraversal() throws IOException {
        SharedSpaceStore store = new SharedSpaceStore(tempDir);
        File evil = new File(tempDir, "evil.musespace.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(evil))) {
            zos.putNextEntry(new ZipEntry("../pwn.txt"));
            zos.write("bad".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        try {
            store.importWorkspaceArchive(evil, Collections.singletonList(1L), null, null);
            fail("Expected IOException for zip-slip");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("traversal") || expected.getMessage().contains("Unsafe"));
        }
    }

    @Test
    public void deleteLastWorkspaceLeavesStoreEmpty() throws IOException {
        SharedSpaceStore store = new SharedSpaceStore(tempDir);
        SharedSpaceStore.WorkspaceInfo ws = store.createWorkspace("临时", Collections.singletonList(1L), null);
        SharedSpaceStore.ArtifactItem item = store.addNoteText(ws.id, "temp", 1L, "t", "");
        File file = store.getArtifactFile(ws.id, item.id);
        assertNotNull(file);
        assertTrue(file.isFile());

        store.deleteWorkspace(ws.id);
        assertTrue(store.listWorkspaces().isEmpty());
        assertNull(store.getActiveWorkspaceId());
        assertFalse(file.exists());
    }
}
