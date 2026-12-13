package local.idea.webdav.sync;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class DownloadSyncTest {
    private static final Set<SyncCategory> KEYMAPS = Set.of(SyncCategory.KEYMAPS);
    private static final Set<SyncCategory> COLORS = Set.of(SyncCategory.COLORS);
    private static final String UPDATED = "keymaps/update.xml";
    private static final String DELETED = "keymaps/delete.xml";
    private static final String LOCAL = "keymaps/local.xml";
    private static final String ADDED = "keymaps/add.xml";
    private static final String SAME = "keymaps/same.xml";
    private static final String COLOR = "colors/local.icls";
    private static final String ACTIVE_KEYS = "active-keymap.txt";
    private static final byte[] BASE = xml("base");
    private static final byte[] CLOUD = xml("cloud");
    private static final byte[] MINE = xml("mine");

    @TempDir Path config;

    @Test void readOnlyGetWithNoEtagAppliesScopedAddChangeDeleteAndPreservesLocalChanges() throws Exception {
        write(UPDATED, BASE);
        write(DELETED, BASE);
        write(LOCAL, BASE);
        write(COLOR, MINE);
        write("keymaps/readme.md", "leave untouched".getBytes(StandardCharsets.UTF_8));
        var initial = local(KEYMAPS);
        var store = new SyncStore(config);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var methods = new CopyOnWriteArrayList<String>();
        var cloud = new Snapshot(Map.of(UPDATED, CLOUD, ADDED, CLOUD, LOCAL, BASE, SAME, MINE, COLOR, CLOUD), "plugin");
        byte[] archive = cloud.encode();
        server.createContext("/dav/" + WebDavClient.FILE, exchange -> {
            methods.add(exchange.getRequestMethod());
            try (exchange) {
                exchange.sendResponseHeaders(200, archive.length);
                exchange.getResponseBody().write(archive);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/dav/";
            var context = SyncStore.Context.of(url, "account");
            store.recordUpload(context, initial, KEYMAPS);
            write(LOCAL, MINE);
            write(SAME, MINE);
            Snapshot downloaded = new WebDavClient().downloadReadOnly(url, "account", "test", KEYMAPS);
            var plan = new SyncPlan(local(KEYMAPS), downloaded, KEYMAPS, store.baseline(context));
            assertTrue(plan.conflicts().isEmpty());
            store.applyOnExit(context, plan.resolve(Map.of()), Map.of());

            assertEquals(List.of("GET"), methods);
            assertArrayEquals(CLOUD, read(UPDATED));
            assertArrayEquals(CLOUD, read(ADDED));
            assertArrayEquals(MINE, read(LOCAL));
            assertArrayEquals(MINE, read(SAME));
            assertArrayEquals(MINE, read(COLOR));
            assertEquals("leave untouched", Files.readString(config.resolve("keymaps/readme.md")));
            assertFalse(Files.exists(config.resolve(DELETED)));

            var result = store.lastResult();
            assertEquals("success", result.status());
            var before = Snapshot.decode(Files.readAllBytes(config.resolve(result.backup())));
            assertEquals(Set.of(UPDATED, DELETED, LOCAL, SAME), before.files.keySet());
            assertArrayEquals(BASE, before.files.get(UPDATED));
            assertArrayEquals(MINE, before.files.get(LOCAL));
            assertFalse(store.baseline(context).containsKey(DELETED));
            assertTrue(new SyncPlan(local(KEYMAPS), downloaded, KEYMAPS, store.baseline(context)).conflicts().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test void firstSyncRequiresChoicesForExistingDifferencesAndRememberingLocalIsPerFile() throws Exception {
        write(UPDATED, MINE);
        write(LOCAL, MINE);
        write(SAME, BASE);
        var store = new SyncStore(config);
        var context = context("user");
        var cloud = new Snapshot(Map.of(UPDATED, CLOUD, SAME, CLOUD, ADDED, CLOUD), null);
        var plan = new SyncPlan(local(KEYMAPS), cloud, KEYMAPS, store.baseline(context));
        assertEquals(Set.of(UPDATED, SAME), Set.copyOf(plan.conflicts().stream().map(SyncPlan.Change::path).toList()));
        assertThrows(IllegalArgumentException.class, () -> plan.resolve(Map.of(UPDATED, SyncPlan.Choice.LOCAL)));

        // 用户关闭冲突窗口时不提交计划，配置和基线保持原样。
        assertTrue(store.baseline(context).isEmpty());
        assertArrayEquals(BASE, read(SAME));
        assertFalse(Files.exists(config.resolve(ADDED)));
        store.applyOnExit(context, plan.resolve(Map.of(UPDATED, SyncPlan.Choice.LOCAL, SAME, SyncPlan.Choice.CLOUD)), Map.of());
        assertArrayEquals(MINE, read(UPDATED));
        assertArrayEquals(MINE, read(LOCAL));
        assertArrayEquals(CLOUD, read(SAME));
        assertArrayEquals(CLOUD, read(ADDED));

        var repeated = new SyncPlan(local(KEYMAPS), cloud, KEYMAPS, store.baseline(context));
        assertTrue(repeated.conflicts().isEmpty());
        assertTrue(repeated.resolve(Map.of()).changes().isEmpty());
        var newerCloud = new Snapshot(Map.of(SAME, BASE, ADDED, CLOUD), null);
        Files.delete(config.resolve(SAME));
        var changedBoth = new SyncPlan(local(KEYMAPS), newerCloud, KEYMAPS, store.baseline(context));
        assertEquals(Set.of(UPDATED, SAME), Set.copyOf(changedBoth.conflicts().stream().map(SyncPlan.Change::path).toList()));
        assertNull(changedBoth.conflicts().stream().filter(c -> c.path().equals(UPDATED)).findFirst().orElseThrow().cloud());
        assertNull(changedBoth.conflicts().stream().filter(c -> c.path().equals(SAME)).findFirst().orElseThrow().local());
    }

    @Test void usesOnlyUploadedSnapshotAndIsolatesBaselinesByProfileAddressAccountAndCategory() throws Exception {
        write(UPDATED, BASE);
        write(COLOR, BASE);
        var store = new SyncStore(config);
        var context = context("user");
        var preview = new UploadPreview(new WebDavClient.RemoteState(false, null, null), local(KEYMAPS), KEYMAPS);
        write(UPDATED, MINE);
        store.recordUpload(context, preview.uploadedSelection(), KEYMAPS);
        store.recordUpload(context, local(COLORS), COLORS);
        assertEquals(Map.of(UPDATED, Snapshot.sha(BASE), COLOR, Snapshot.sha(BASE)), store.baseline(context));
        assertEquals(context, SyncStore.Context.of("https://WEBDAV.example:443/dav/", "user"));
        assertTrue(store.baseline(context("other")).isEmpty());
        assertTrue(store.baseline(SyncStore.Context.of("https://webdav.example/different", "user")).isEmpty());
        assertTrue(new SyncStore(Files.createDirectory(config.resolve("another-profile"))).baseline(context).isEmpty());

        var cloud = new Snapshot(Map.of(UPDATED, BASE), null);
        var plan = new SyncPlan(local(KEYMAPS), cloud, KEYMAPS, store.baseline(context));
        store.recordUnchanged(context, plan.resolve(Map.of()));
        assertArrayEquals(MINE, read(UPDATED));
        assertEquals(Snapshot.sha(BASE), store.baseline(context).get(COLOR));
    }

    @Test void changedTargetBeforeExitRefusesEntirePlanAndStaleBaselineAlsoRefuses() throws Exception {
        write(UPDATED, BASE);
        write(DELETED, BASE);
        var store = new SyncStore(config);
        var context = context("user");
        store.recordUpload(context, local(KEYMAPS), KEYMAPS);
        var base = store.baseline(context);
        var cloud = new Snapshot(Map.of(UPDATED, CLOUD, ADDED, CLOUD), null);
        var plan = new SyncPlan(local(KEYMAPS), cloud, KEYMAPS, base).resolve(Map.of());
        write(UPDATED, MINE);
        var error = assertThrows(IOException.class, () -> store.applyOnExit(context, plan, Map.of()));
        assertTrue(error.getMessage().contains(UPDATED));
        assertEquals("failed", store.lastResult().status());
        assertArrayEquals(MINE, read(UPDATED));
        assertArrayEquals(BASE, read(DELETED));
        assertFalse(Files.exists(config.resolve(ADDED)));
        assertEquals(base, store.baseline(context));
        store.recordUpload(context, local(KEYMAPS), KEYMAPS);
        assertThrows(IOException.class, () -> store.verifyBaseline(context, plan));
    }

    @Test void newSelectionMetadataUpdatesOnlyTwoLocalOptionFieldsAndOldArchivePreservesThem() throws Exception {
        var scope = Set.of(SyncCategory.KEYMAPS, SyncCategory.COLORS);
        String keys = "options/windows/keymap.xml";
        String colors = "options/colors.scheme.xml";
        write(keys, "<application><component name='KeymapManager'><active_keymap name='Default'/></component><component name='Else'><option value='untouched'/></component></application>".getBytes(StandardCharsets.UTF_8));
        byte[] legacyOptions = "<application><component name='KeymapManager'><active_keymap name='Legacy'/></component></application>".getBytes(StandardCharsets.UTF_8);
        write("options/keymap.xml", legacyOptions);
        write(colors, "<application><component name='EditorColorsManagerImpl'><option name='USE_ONLY_MONOSPACED_FONTS' value='false'/><global_color_scheme name='Default'/></component></application>".getBytes(StandardCharsets.UTF_8));
        write("options/other.xml", MINE);
        var selection = Map.of(SyncCategory.KEYMAPS, "Default", SyncCategory.COLORS, "Default");
        var local = new ConfigStore(config).exportSnapshot(null, scope, selection);
        var cloud = Snapshot.decode(new Snapshot(Map.of(
                UPDATED, "<keymap name='Cloud keys'/>".getBytes(StandardCharsets.UTF_8),
                COLOR, "<scheme name='Cloud colors'/>".getBytes(StandardCharsets.UTF_8)),
                "plugin", Map.of(SyncCategory.KEYMAPS, "Cloud keys", SyncCategory.COLORS, "Cloud colors")).encode());
        assertEquals(Map.of(SyncCategory.KEYMAPS, "Cloud keys"), cloud.filtered(KEYMAPS).activeSchemes);
        var context = context("user");
        var store = new SyncStore(config);
        var plan = new SyncPlan(local, cloud, scope, store.baseline(context));
        var runtime = Map.of(
                SyncCategory.KEYMAPS, new ActiveSchemeSettings.State(config.resolve(keys), "Default", Set.of("Default")),
                SyncCategory.COLORS, new ActiveSchemeSettings.State(config.resolve(colors), "Default", Set.of("Default")));
        store.applyOnExit(context, plan.resolve(Map.of(ACTIVE_KEYS, SyncPlan.Choice.CLOUD, "active-colors.txt", SyncPlan.Choice.CLOUD)), runtime);
        assertTrue(Files.readString(config.resolve(keys)).contains("name=\"Cloud keys\""));
        assertTrue(Files.readString(config.resolve(keys)).contains("value=\"untouched\""));
        assertArrayEquals(legacyOptions, read("options/keymap.xml"));
        assertTrue(Files.readString(config.resolve(colors)).contains("name=\"Cloud colors\""));
        assertTrue(Files.readString(config.resolve(colors)).contains("value=\"false\""));
        assertArrayEquals(MINE, read("options/other.xml"));
        assertEquals(selection, Snapshot.decode(Files.readAllBytes(config.resolve(store.lastResult().backup()))).activeSchemes);

        byte[] oldKeys = read(keys);
        byte[] oldColors = read(colors);
        var oldCloud = Snapshot.decode(new Snapshot(Map.of(UPDATED, cloud.files.get(UPDATED), COLOR, cloud.files.get(COLOR)), null).encode());
        var restarted = new ConfigStore(config).exportSnapshot(null, scope, cloud.activeSchemes);
        var legacy = new SyncPlan(restarted, oldCloud, scope, store.baseline(context));
        store.recordUnchanged(context, legacy.resolve(Map.of()));
        assertArrayEquals(oldKeys, read(keys));
        assertArrayEquals(oldColors, read(colors));
        assertTrue(store.baseline(context).containsKey(ACTIVE_KEYS));
    }

    @Test void legacyKeymapOptionsRemainWhilePerOsFileIsCreatedAndTakesPrecedence() throws Exception {
        byte[] legacyOptions = "<application><component name='KeymapManager'><active_keymap name='Legacy'/></component><component name='Else'><option value='untouched'/></component></application>".getBytes(StandardCharsets.UTF_8);
        String legacy = "options/keymap.xml";
        String actual = "options/linux/keymap.xml";
        write(legacy, legacyOptions);
        var local = new Snapshot(Map.of(), null, Map.of(SyncCategory.KEYMAPS, "Legacy"));
        var cloud = new Snapshot(Map.of(), null, Map.of(SyncCategory.KEYMAPS, "Cloud"));
        var store = new SyncStore(config);
        var context = context("user");
        var plan = new SyncPlan(local, cloud, KEYMAPS, Map.of()).resolve(Map.of(ACTIVE_KEYS, SyncPlan.Choice.CLOUD));

        var legacyStorage = new ActiveSchemeSettings.State(config.resolve(legacy), "Legacy", Set.of("Legacy", "Cloud"));
        IOException legacyError = assertThrows(IOException.class, () -> store.applyOnExit(context, plan, Map.of(SyncCategory.KEYMAPS, legacyStorage)));
        assertTrue(legacyError.getMessage().contains("Unexpected scheme settings path"));
        assertArrayEquals(legacyOptions, read(legacy));
        assertTrue(store.baseline(context).isEmpty());
        assertFalse(Files.exists(config.resolve(actual)));

        var platformStorage = new ActiveSchemeSettings.State(config.resolve(actual), "Legacy", Set.of("Legacy", "Cloud"));
        store.applyOnExit(context, plan, Map.of(SyncCategory.KEYMAPS, platformStorage));
        assertArrayEquals(legacyOptions, read(legacy));
        assertTrue(Files.readString(config.resolve(actual)).contains("name=\"Cloud\""));
        assertEquals("success", store.lastResult().status());
    }

    @Test void unavailableActiveSchemeDoesNotOverwriteLocalChoiceOrAdvanceItsBaseline() throws Exception {
        var selected = Map.of(SyncCategory.KEYMAPS, "Current");
        var local = new ConfigStore(config).exportSnapshot(null, KEYMAPS, selected);
        var cloud = new Snapshot(Map.of(UPDATED, CLOUD), null, Map.of(SyncCategory.KEYMAPS, "Unavailable"));
        var context = context("user");
        var store = new SyncStore(config);
        var plan = new SyncPlan(local, cloud, KEYMAPS, Map.of()).resolve(Map.of(ACTIVE_KEYS, SyncPlan.Choice.CLOUD));
        Path options = config.resolve("options/windows/keymap.xml");
        store.applyOnExit(context, plan, Map.of(SyncCategory.KEYMAPS, new ActiveSchemeSettings.State(options, "Current", Set.of("Current"))));
        assertEquals(List.of(SyncCategory.KEYMAPS), store.lastResult().skipped());
        assertFalse(Files.exists(options));
        assertFalse(store.baseline(context).containsKey(ACTIVE_KEYS));
        assertArrayEquals(CLOUD, read(UPDATED));
    }

    @Test void legacyRemovalOrRenameOfActiveSchemeNeedsAChoiceUnlessAReplacementCanBeActivated() throws Exception {
        byte[] personal = "<keymap name='Personal'/>".getBytes(StandardCharsets.UTF_8);
        byte[] renamed = "<keymap name='Renamed'/>".getBytes(StandardCharsets.UTF_8);
        write(UPDATED, personal);
        var current = Map.of(SyncCategory.KEYMAPS, "Personal");
        var local = new ConfigStore(config).exportSnapshot(null, KEYMAPS, current);
        var context = context("user");
        var store = new SyncStore(config);
        store.recordUpload(context, local, KEYMAPS);
        var baseline = store.baseline(context);

        var renamedCloud = new Snapshot(Map.of(UPDATED, renamed), null);
        var renamedPlan = new SyncPlan(local, renamedCloud, KEYMAPS, baseline);
        assertEquals(1, renamedPlan.conflicts().size());
        assertTrue(renamedPlan.conflicts().getFirst().risksActiveSelection());
        var removedPlan = new SyncPlan(local, new Snapshot(Map.of(), null), KEYMAPS, baseline);
        assertTrue(removedPlan.conflicts().getFirst().risksActiveSelection());

        var safeCloud = new Snapshot(Map.of(UPDATED, renamed), null, Map.of(SyncCategory.KEYMAPS, "Renamed"));
        var safePlan = new SyncPlan(local, safeCloud, KEYMAPS, baseline);
        assertTrue(safePlan.conflicts().isEmpty());
        assertEquals(2, safePlan.resolve(Map.of()).changes().size());

        store.recordUnchanged(context, renamedPlan.resolve(Map.of(UPDATED, SyncPlan.Choice.LOCAL)));
        assertTrue(new SyncPlan(local, renamedCloud, KEYMAPS, store.baseline(context)).conflicts().isEmpty());
        assertArrayEquals(personal, read(UPDATED));
    }

    @Test void retryingAnInterruptedSyncWithNoChangesClearsOnlyThatSourceAndScope() throws Exception {
        var context = context("user");
        var other = context("other");
        var store = new SyncStore(config);
        String marker = SyncStore.interruptionPath(context, KEYMAPS);
        String otherScope = SyncStore.interruptionPath(context, COLORS);
        String otherContext = SyncStore.interruptionPath(other, KEYMAPS);
        String allCategoriesMarker = SyncStore.interruptionPath(context, java.util.EnumSet.allOf(SyncCategory.class));
        assertTrue(Path.of(allCategoriesMarker).getFileName().toString().length() <= 120);
        String backup = ".webdav-sync/backup-before-crash.zip";
        write(backup, new Snapshot(Map.of(UPDATED, BASE), null).encode());
        byte[] interrupted = ("status=interrupted\nbackup=" + backup + "\n").getBytes(StandardCharsets.UTF_8);
        for (String pending : List.of(marker, otherScope, otherContext)) write(pending, interrupted);
        assertEquals("interrupted", store.lastResult().status());
        var blank = new Snapshot(Map.of(), null);

        var plan = new SyncPlan(blank, blank, KEYMAPS, Map.of()).resolve(Map.of());
        store.recordUnchanged(context, plan);
        assertFalse(Files.exists(config.resolve(marker)));
        assertTrue(Files.exists(config.resolve(backup)));
        assertTrue(Files.exists(config.resolve(otherScope)));
        assertTrue(Files.exists(config.resolve(otherContext)));
        assertEquals("interrupted", store.lastResult().status());
        store.recordUnchanged(other, plan);
        store.recordUnchanged(context, new SyncPlan(blank, blank, COLORS, Map.of()).resolve(Map.of()));
        assertEquals("success", store.lastResult().status());
        assertEquals(backup, store.lastResult().backup());
    }

    @Test void unavailableCloudSchemeIsSkippedUpFrontWithoutRestartLoop() throws Exception {
        var selected = Map.of(SyncCategory.KEYMAPS, "Default");
        var local = new ConfigStore(config).exportSnapshot(null, KEYMAPS, selected);
        var store = new SyncStore(config);
        var context = context("user");
        store.recordUpload(context, local, KEYMAPS);

        var cloud = new Snapshot(Map.of(), null, Map.of(SyncCategory.KEYMAPS, "MissingPluginKeymap"));
        var available = Map.of(SyncCategory.KEYMAPS, Set.of("Default", "macOS"));
        var plan = new SyncPlan(local, cloud, KEYMAPS, store.baseline(context), available);
        assertTrue(plan.conflicts().isEmpty());
        assertEquals(List.of(SyncCategory.KEYMAPS), plan.skippedActiveSchemes());
        var resolved = plan.resolve(Map.of());
        assertTrue(resolved.changes().isEmpty());
        assertEquals(List.of(SyncCategory.KEYMAPS), resolved.skippedActiveSchemes());

        store.recordUnchanged(context, resolved);
        assertEquals(SyncStore.STATUS_SUCCESS, store.lastResult().status());
        assertEquals(List.of(SyncCategory.KEYMAPS), store.lastResult().skipped());
        assertEquals(Snapshot.sha("Default".getBytes(StandardCharsets.UTF_8)), store.baseline(context).get(ACTIVE_KEYS));
    }

    @Test void bundledEditableColorSchemeOverrideRemovalIsNotTreatedAsUnavailable() throws Exception {
        byte[] override = "<scheme name='_@user_Dark' parent_scheme='Darcula'/>".getBytes(StandardCharsets.UTF_8);
        write("colors/_@user_Dark.icls", override);
        var store = new SyncStore(config);
        var context = context("user");
        var localBefore = new ConfigStore(config).exportSnapshot(null, COLORS, Map.of(SyncCategory.COLORS, "_@user_Dark"));
        store.recordUpload(context, localBefore, COLORS);

        var cloud = new Snapshot(Map.of(), null, Map.of(SyncCategory.COLORS, "_@user_Dark"));
        var available = Map.of(SyncCategory.COLORS, Set.of("Dark", "_@user_Dark", "Default"));
        var plan = new SyncPlan(localBefore, cloud, COLORS, store.baseline(context), available);
        assertTrue(plan.conflicts().isEmpty());
        assertTrue(plan.skippedActiveSchemes().isEmpty());

        String colorsOption = "options/colors.scheme.xml";
        var switchContext = context("other");
        var switchPlan = new SyncPlan(
                new ConfigStore(config).exportSnapshot(null, COLORS, Map.of(SyncCategory.COLORS, "Default")),
                cloud, COLORS, Map.of(), available
        ).resolve(Map.of("active-colors.txt", SyncPlan.Choice.CLOUD));
        store.applyOnExit(switchContext, switchPlan, Map.of(
                SyncCategory.COLORS, new ActiveSchemeSettings.State(config.resolve(colorsOption), "Default", Set.of("Dark", "_@user_Dark", "Default"))
        ));
        assertTrue(store.lastResult().skipped().isEmpty());
        assertTrue(Files.readString(config.resolve(colorsOption)).contains("name=\"_@user_Dark\""));
    }

    @Test void caseInsensitivePathCollisionIsRejectedEarlyInSyncPlan() throws Exception {
        write("keymaps/Foo.xml", BASE);
        var local = local(KEYMAPS);
        var cloud = new Snapshot(Map.of("keymaps/foo.xml", CLOUD), null);
        assertThrows(IOException.class, () -> new SyncPlan(local, cloud, KEYMAPS, Map.of()));
    }

    @Test void recordUnchangedClearsPreviousFailedStatusAndDismissClearsStaleMarkers() throws Exception {
        var store = new SyncStore(config);
        var context = context("user");
        store.recordFailure(new IOException("Transient failure"));
        assertEquals(SyncStore.STATUS_FAILED, store.lastResult().status());

        var blank = new Snapshot(Map.of(), null);
        store.recordUnchanged(context, new SyncPlan(blank, blank, KEYMAPS, Map.of()).resolve(Map.of()));
        assertEquals(SyncStore.STATUS_SUCCESS, store.lastResult().status());

        String stale = SyncStore.interruptionPath(context("other"), COLORS);
        write(stale, "status=interrupted\nbackup=.webdav-sync/old.zip\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(SyncStore.STATUS_INTERRUPTED, store.lastResult().status());
        store.dismissInterruptions();
        assertEquals(SyncStore.STATUS_SUCCESS, store.lastResult().status());
    }

    @Test void interruptedRetryWithOnlySkippedActiveSchemeStillClearsMarker() throws Exception {
        var store = new SyncStore(config);
        var context = context("user");
        String marker = SyncStore.interruptionPath(context, KEYMAPS);
        String backup = ".webdav-sync/backup-prior.zip";
        write(marker, ("status=interrupted\nbackup=" + backup + "\n").getBytes(StandardCharsets.UTF_8));

        var local = new ConfigStore(config).exportSnapshot(null, KEYMAPS, Map.of(SyncCategory.KEYMAPS, "Current"));
        var cloud = new Snapshot(Map.of(), null, Map.of(SyncCategory.KEYMAPS, "Unavailable"));
        var plan = new SyncPlan(local, cloud, KEYMAPS, Map.of()).resolve(Map.of(ACTIVE_KEYS, SyncPlan.Choice.CLOUD));
        Path options = config.resolve("options/windows/keymap.xml");
        store.applyOnExit(context, plan, Map.of(
                SyncCategory.KEYMAPS, new ActiveSchemeSettings.State(options, "Current", Set.of("Current"))
        ));

        assertFalse(Files.exists(config.resolve(marker)));
        assertEquals(SyncStore.STATUS_SUCCESS, store.lastResult().status());
        assertEquals(List.of(SyncCategory.KEYMAPS), store.lastResult().skipped());
        assertEquals(backup, store.lastResult().backup());
    }

    @Test void symlinkedConfigAncestorWorksForActiveSchemeOptionPath(@TempDir Path rootTmp) throws Exception {
        Path realConfig = Files.createDirectory(rootTmp.resolve("real-config"));
        Path symlinkConfig = Files.createSymbolicLink(rootTmp.resolve("link-config"), realConfig);
        var store = new SyncStore(symlinkConfig);
        var context = context("user");
        var local = new Snapshot(Map.of(), null, Map.of(SyncCategory.KEYMAPS, "Default"));
        var cloud = new Snapshot(Map.of(), null, Map.of(SyncCategory.KEYMAPS, "Cloud"));
        var plan = new SyncPlan(local, cloud, KEYMAPS, Map.of()).resolve(Map.of(ACTIVE_KEYS, SyncPlan.Choice.CLOUD));
        Path optionViaSymlink = symlinkConfig.resolve("options/mac/keymap.xml");
        store.applyOnExit(context, plan, Map.of(
                SyncCategory.KEYMAPS, new ActiveSchemeSettings.State(optionViaSymlink, "Default", Set.of("Default", "Cloud"))
        ));
        assertTrue(Files.readString(realConfig.resolve("options/mac/keymap.xml")).contains("name=\"Cloud\""));
    }

    private static SyncStore.Context context(String user) throws IOException {
        return SyncStore.Context.of("https://webdav.example/dav", user);
    }

    private Snapshot local(Set<SyncCategory> scope) throws IOException {
        return new ConfigStore(config).exportSnapshot(null, scope);
    }

    private void write(String relative, byte[] contents) throws IOException {
        Path target = config.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.write(target, contents);
    }

    private byte[] read(String relative) throws IOException {
        return Files.readAllBytes(config.resolve(relative));
    }

    private static byte[] xml(String name) {
        return ("<settings id='" + name + "'/>").getBytes(StandardCharsets.UTF_8);
    }
}
