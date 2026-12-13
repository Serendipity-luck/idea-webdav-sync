package local.idea.webdav.sync;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class UploadRestoreTest {
    @Test void previewDescribesCloudChangesAndClearedCategories(@TempDir Path dir) throws Exception {
        writeSetting(dir, "keymaps/new.xml", "<new/>");
        writeSetting(dir, "keymaps/change.xml", "<local/>");
        writeSetting(dir, "keymaps/same.xml", "<same/>");
        Files.createDirectory(dir.resolve("colors"));
        var remote = new Snapshot(Map.of(
            "keymaps/old.xml", bytes("<old/>"),
            "keymaps/change.xml", bytes("<cloud/>"),
            "keymaps/same.xml", bytes("<same/>"),
            "colors/cloud.icls", bytes("<scheme/>"),
            "quicklists/cloud.xml", bytes("<list/>"),
            "dictionaries/untouched.xml", bytes("<dict/>")
        ), "old.plugin\n");
        var selected = EnumSet.of(SyncCategory.KEYMAPS, SyncCategory.COLORS, SyncCategory.QUICKLISTS, SyncCategory.PLUGINS);
        var preview = new ConfigStore(dir).previewUpload(new WebDavClient.RemoteState(true, "\"one\"", remote), "new.plugin\n", selected);

        assertTrue(preview.remoteExists());
        assertEquals(List.of("keymaps/new.xml"), preview.added());
        assertEquals(List.of("keymaps/change.xml", "plugins.txt"), preview.modified());
        assertEquals(List.of("colors/cloud.icls", "keymaps/old.xml", "quicklists/cloud.xml"), preview.deleted());
        assertEquals(List.of(SyncCategory.COLORS, SyncCategory.QUICKLISTS), preview.clearedCategories());
        assertEquals("old.plugin\n", preview.remotePlugins());
    }

    @Test void firstPreviewShowsAdditionsAndUnchangedPreviewShowsNone(@TempDir Path dir) throws Exception {
        writeSetting(dir, "keymaps/new.xml", "<new/>");
        var scope = EnumSet.of(SyncCategory.KEYMAPS, SyncCategory.PLUGINS);
        var store = new ConfigStore(dir);
        var client = new WebDavClient();
        try (var dav = new DavServer()) {
            var first = store.previewUpload(client.download(dav.url(), "", ""), "plugin\n", scope);
            assertFalse(first.remoteExists());
            assertEquals(List.of("keymaps/new.xml", "plugins.txt"), first.added());
            assertTrue(first.deleted().isEmpty());
            assertTrue(first.modified().isEmpty());
            assertNull(first.remotePlugins());
            first.upload(client, dav.url(), "", "");

            var unchanged = store.previewUpload(client.download(dav.url(), "", ""), "plugin\n", scope);
            assertTrue(unchanged.remoteExists());
            assertTrue(unchanged.added().isEmpty());
            assertTrue(unchanged.modified().isEmpty());
            assertTrue(unchanged.deleted().isEmpty());
            assertEquals("plugin\n", unchanged.remotePlugins());
            assertEquals(List.of("GET", "PROPFIND", "PUT", "HEAD", "GET"), List.copyOf(dav.requests));
        }
    }

    @Test void uploadUsesCapturedFilesAndPluginListAndRejectsAStaleVersion(@TempDir Path dir) throws Exception {
        writeSetting(dir, "keymaps/local.xml", "<previewed/>");
        var selected = EnumSet.of(SyncCategory.KEYMAPS, SyncCategory.PLUGINS);
        var store = new ConfigStore(dir);
        var client = new WebDavClient();
        try (var dav = new DavServer()) {
            var original = new Snapshot(Map.of("keymaps/cloud.xml", bytes("<old/>"), "colors/cloud.icls", bytes("<keep/>")), null);
            dav.publish("\"original\"", original.encode());
            var preview = store.previewUpload(client.download(dav.url(), "", ""), "previewed.plugin\n", selected);
            assertEquals(List.of("keymaps/local.xml", "plugins.txt"), preview.added());
            assertEquals(List.of("keymaps/cloud.xml"), preview.deleted());

            writeSetting(dir, "keymaps/local.xml", "invalid XML after preview");
            writeSetting(dir, "keymaps/appeared.xml", "<later/>");
            preview.upload(client, dav.url(), "", "");
            var uploaded = Snapshot.decode(dav.version.get().archive());
            assertEquals(Set.of("keymaps/local.xml", "colors/cloud.icls"), uploaded.files.keySet());
            assertArrayEquals(bytes("<previewed/>"), uploaded.files.get("keymaps/local.xml"));
            assertArrayEquals(original.files.get("colors/cloud.icls"), uploaded.files.get("colors/cloud.icls"));
            assertEquals("previewed.plugin\n", uploaded.plugins);

            writeSetting(dir, "keymaps/local.xml", "<previewed/>");
            var stale = store.previewUpload(client.download(dav.url(), "", ""), "old.plugin\n", selected);
            var latest = new Snapshot(Map.of("keymaps/external.xml", bytes("<external/>")), "external.plugin\n").encode();
            dav.publish("\"latest\"", latest);
            IOException conflict = assertThrows(IOException.class, () -> stale.upload(client, dav.url(), "", ""));
            assertTrue(conflict.getMessage().contains("HTTP 412"));
            assertArrayEquals(latest, dav.version.get().archive());
            assertEquals(List.of("GET", "PUT", "HEAD", "GET", "PUT"), List.copyOf(dav.requests));
        }
    }

    @Test void restoreDownloadsLatestOnceAndSavesOnlySelectedFiles(@TempDir Path dir) throws Exception {
        Path config = Files.createDirectory(dir.resolve("config"));
        writeSetting(config, "keymaps/local.xml", "<local/>");
        var store = new ConfigStore(config);
        var client = new WebDavClient();
        var selected = EnumSet.of(SyncCategory.KEYMAPS);
        try (var dav = new DavServer()) {
            dav.publish("\"old\"", new Snapshot(Map.of("keymaps/old.xml", bytes("<old/>")), null).encode());
            var latest = new Snapshot(Map.of("keymaps/latest.xml", bytes("<latest/>"), "colors/cloud.icls", bytes("<scheme/>")), "cloud.plugin\n");
            dav.publish(null, latest.encode());
            assertThrows(IllegalArgumentException.class, () -> client.downloadForRestore(dav.url(), "", "", Set.of()));
            byte[] archive = client.downloadForRestore(dav.url(), "", "", selected);
            assertEquals(List.of("GET"), List.copyOf(dav.requests));

            Path target = dir.resolve("cloud.zip");
            store.saveArchive(target, archive);
            assertThrows(FileAlreadyExistsException.class, () -> store.saveArchive(target, bytes("different")));
            var exported = Snapshot.decode(Files.readAllBytes(target));
            assertEquals(Set.of("keymaps/latest.xml"), exported.files.keySet());
            assertArrayEquals(latest.files.get("keymaps/latest.xml"), exported.files.get("keymaps/latest.xml"));
            assertNull(exported.plugins);
            assertThrows(IOException.class, () -> store.saveArchive(config.resolve("restore.zip"), archive));
            assertFalse(Files.exists(config.resolve("restore.zip")));
            assertEquals("<local/>", Files.readString(config.resolve("keymaps/local.xml")));

            dav.publish(null, bytes("invalid ZIP"));
            assertThrows(IOException.class, () -> client.downloadForRestore(dav.url(), "", "", selected));
            dav.version.set(null);
            assertNull(client.downloadForRestore(dav.url(), "", "", selected));
            assertEquals(List.of("GET", "GET", "GET"), List.copyOf(dav.requests));
        }
    }

    @Test void missingCategoryIsEmptyButInvalidDirectoryIsAnError(@TempDir Path dir) throws Exception {
        var scope = EnumSet.of(SyncCategory.KEYMAPS);
        var remote = new WebDavClient.RemoteState(true, "\"one\"", new Snapshot(Map.of("keymaps/old.xml", bytes("<old/>")), null));
        assertEquals(List.of("keymaps/old.xml"), new ConfigStore(dir).previewUpload(remote, "", scope).deleted());
        assertThrows(IOException.class, () -> new ConfigStore(dir.resolve("missing-config")).previewUpload(remote, "", scope));
        Files.writeString(dir.resolve("keymaps"), "not a directory");
        assertThrows(IOException.class, () -> new ConfigStore(dir).previewUpload(remote, "", scope));
    }

    @Test void traversalAndUnreadableSettingAbortRatherThanPreviewingDeletion(@TempDir Path dir) throws Exception {
        assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path unreadable = writeSetting(dir, "fileTemplates/nested/Class.java", "class Example {}");
        var scope = EnumSet.of(SyncCategory.FILE_TEMPLATES);
        var remote = new WebDavClient.RemoteState(true, "\"one\"",
            new Snapshot(Map.of("fileTemplates/nested/Class.java", bytes("class Cloud {}")), null));
        for (Path blocked : List.of(unreadable.getParent(), unreadable)) {
            var original = Files.getPosixFilePermissions(blocked);
            try {
                Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("---------"));
                assumeFalse(Files.isReadable(blocked));
                assertThrows(IOException.class, () -> new ConfigStore(dir).previewUpload(remote, "", scope));
            } finally {
                Files.setPosixFilePermissions(blocked, original);
            }
        }
    }

    @Test void restoreRejectsAPathAliasingTheIdeConfig(@TempDir Path dir) throws Exception {
        assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        Path config = Files.createDirectory(dir.resolve("config"));
        Path alias = Files.createSymbolicLink(dir.resolve("alias"), config);
        byte[] archive = new Snapshot(Map.of(), null).encode();
        assertThrows(IOException.class, () -> new ConfigStore(config).saveArchive(alias.resolve("restore.zip"), archive));
        assertFalse(Files.exists(config.resolve("restore.zip")));
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static Path writeSetting(Path dir, String relative, String text) throws IOException {
        Path target = dir.resolve(relative);
        Files.createDirectories(target.getParent());
        return Files.writeString(target, text);
    }

    private static final class DavServer implements AutoCloseable {
        private record Version(String etag, byte[] archive) {}
        private final AtomicReference<Version> version = new AtomicReference<>();
        private final Queue<String> requests = new ConcurrentLinkedQueue<>();
        private final HttpServer server;

        private DavServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/dav/" + WebDavClient.FILE, this::snapshotRequest);
            server.createContext("/dav/", exchange -> {
                try (exchange) {
                    String method = exchange.getRequestMethod();
                    requests.add(method);
                    exchange.sendResponseHeaders(method.equals("PROPFIND") ? 207 : 405, -1);
                }
            });
            server.start();
        }

        private void snapshotRequest(HttpExchange exchange) throws IOException {
            try (exchange) {
                String method = exchange.getRequestMethod();
                requests.add(method);
                var current = version.get();
                if (method.equals("PUT")) {
                    var headers = exchange.getRequestHeaders();
                    boolean matches = current == null ? "*".equals(headers.getFirst("If-None-Match"))
                        : Objects.equals(current.etag(), headers.getFirst("If-Match"));
                    if (!matches) {
                        exchange.sendResponseHeaders(412, -1);
                        return;
                    }
                    publish("\"uploaded\"", exchange.getRequestBody().readAllBytes());
                    exchange.sendResponseHeaders(204, -1);
                } else if (current == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    if (current.etag() != null) exchange.getResponseHeaders().set("ETag", current.etag());
                    boolean get = method.equals("GET");
                    exchange.sendResponseHeaders(200, get ? current.archive().length : -1);
                    if (get) exchange.getResponseBody().write(current.archive());
                }
            }
        }

        private void publish(String etag, byte[] archive) { version.set(new Version(etag, archive)); }

        private String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/dav/"; }

        @Override public void close() { server.stop(0); }
    }
}
