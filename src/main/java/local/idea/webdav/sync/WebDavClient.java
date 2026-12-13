package local.idea.webdav.sync;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

/**
 * Minimal WebDAV client with strong ETag optimistic locking and no auto-redirect.
 */
public final class WebDavClient implements AutoCloseable {
    public static final String FILE = "idea-settings-snapshot.zip";

    public record RemoteState(boolean exists, String etag, Snapshot snapshot) {}

    public record ConnectionStatus(boolean snapshotExists, String strongEtag) {}

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public static URI fileUri(String baseUrl) throws IOException {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IOException("Invalid URL");
        }
        try {
            URI u = new URI(baseUrl.trim()).normalize();
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null || u.getUserInfo() != null
                    || u.getQuery() != null || u.getFragment() != null) {
                throw new IOException("Invalid URL");
            }
            boolean localhost = host.equalsIgnoreCase("localhost")
                    || host.equals("127.0.0.1")
                    || host.equals("::1")
                    || host.equals("[::1]");
            if (!scheme.equalsIgnoreCase("https") && !(scheme.equalsIgnoreCase("http") && localhost)) {
                throw new IOException("HTTPS required (localhost HTTP allowed for tests)");
            }
            String rawPath = u.getRawPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }
            if (!rawPath.endsWith("/")) {
                rawPath += "/";
            }
            String authority = u.getPort() == -1 ? host : host + ":" + u.getPort();
            return new URI(scheme.toLowerCase(Locale.ROOT) + "://" + authority + rawPath);
        } catch (URISyntaxException e) {
            throw new IOException("Invalid URL", e);
        }
    }

    public static URI dirUri(String baseUrl) throws IOException {
        return fileUri(baseUrl);
    }

    private static URI snapUri(String baseUrl) throws IOException {
        URI directory = dirUri(baseUrl);
        try {
            return new URI(directory.toString() + FILE);
        } catch (URISyntaxException e) {
            throw new IOException("Invalid URL", e);
        }
    }

    static String strongEtag(String etag) throws IOException {
        if (etag == null) {
            throw new IOException("Server did not return ETag; unsafe overwrite refused");
        }
        String parsed = parseStrongEtag(etag);
        if (parsed == null) {
            throw new IOException("Strong ETag required: " + etag);
        }
        return parsed;
    }

    private static String parseStrongEtag(String etag) {
        if (etag == null) {
            return null;
        }
        String trimmed = etag.trim();
        if (trimmed.startsWith("W/") || trimmed.startsWith("w/")
                || !trimmed.startsWith("\"") || !trimmed.endsWith("\"") || trimmed.length() < 3) {
            return null;
        }
        return trimmed;
    }

    private HttpRequest.Builder reqTo(URI target, String user, String pass) {
        var builder = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(20));
        if (user != null && !user.isBlank()) {
            String raw = user + ":" + (pass == null ? "" : pass);
            String token = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
            builder.header("Authorization", "Basic " + token);
        }
        return builder;
    }

    private HttpRequest.Builder req(String url, String user, String pass) throws IOException {
        return reqTo(snapUri(url), user, pass);
    }

    private void verifyDirectoryExists(String url, String user, String pass) throws IOException, InterruptedException {
        var response = http.send(
                reqTo(dirUri(url), user, pass)
                        .header("Depth", "0")
                        .method("PROPFIND", HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.discarding()
        );
        if (response.statusCode() == 404) {
            throw new IOException("Remote directory does not exist (HTTP 404)");
        }
        if (response.statusCode() != 207 && response.statusCode() != 200) {
            throw new IOException("Directory check failed HTTP " + response.statusCode());
        }
    }

    public ConnectionStatus testConnection(String url, String user, String pass) throws IOException, InterruptedException {
        var response = http.send(
                req(url, user, pass).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding()
        );
        if (response.statusCode() == 404) {
            verifyDirectoryExists(url, user, pass);
            return new ConnectionStatus(false, null);
        }
        if (response.statusCode() == 200 || response.statusCode() == 204) {
            String strong = parseStrongEtag(response.headers().firstValue("ETag").orElse(null));
            return new ConnectionStatus(true, strong);
        }
        throw new IOException("HTTP " + response.statusCode());
    }

    public String test(String url, String user, String pass) throws IOException, InterruptedException {
        ConnectionStatus status = testConnection(url, user, pass);
        if (!status.snapshotExists()) {
            return "Connected (no remote snapshot yet)";
        }
        if (status.strongEtag() == null) {
            return "Connected (no strong ETag; read-only sync and restore only)";
        }
        return "Connected, ETag=" + status.strongEtag();
    }

    private HttpResponse<InputStream> getSnapshot(String url, String user, String pass) throws IOException, InterruptedException {
        var response = http.send(
                req(url, user, pass).header("Cache-Control", "no-cache").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()
        );
        if (response.statusCode() == 200 || response.statusCode() == 404) {
            return response;
        }
        response.body().close();
        throw new IOException("Download failed HTTP " + response.statusCode());
    }

    private static Snapshot readSnapshot(InputStream body) throws IOException {
        return Snapshot.decode(Snapshot.bounded(body, Snapshot.MAX_ARCHIVE));
    }

    public RemoteState download(String url, String user, String pass) throws IOException, InterruptedException {
        var response = getSnapshot(url, user, pass);
        try (var body = response.body()) {
            if (response.statusCode() == 404) {
                verifyDirectoryExists(url, user, pass);
                return new RemoteState(false, null, null);
            }
            String etag = strongEtag(response.headers().firstValue("ETag").orElse(null));
            return new RemoteState(true, etag, readSnapshot(body));
        }
    }

    /**
     * Downloads a read-only restore archive. Returns null when no remote snapshot exists (HTTP 404).
     */
    public byte[] downloadForRestore(String url, String user, String pass,
                                     Set<SyncCategory> scope) throws IOException, InterruptedException {
        Snapshot snapshot = downloadReadOnly(url, user, pass, scope);
        return snapshot == null ? null : snapshot.encode();
    }

    /**
     * Validates the full remote archive and returns only selected categories; read-only calls do not require ETag.
     */
    public Snapshot downloadReadOnly(String url, String user, String pass,
                                     Set<SyncCategory> scope) throws IOException, InterruptedException {
        SyncCategory.requireSelection(scope);
        var response = getSnapshot(url, user, pass);
        try (var body = response.body()) {
            if (response.statusCode() == 404) {
                return null;
            }
            return readSnapshot(body).filtered(scope);
        }
    }

    public String upload(String url, String user, String pass, Snapshot snap,
                         RemoteState expected) throws IOException, InterruptedException {
        if (expected == null) {
            throw new IOException("Download and preview the remote version before uploading");
        }
        return uploadArchive(url, user, pass, snap.encode(), expected.exists(), expected.etag());
    }

    String uploadArchive(String url, String user, String pass, byte[] archive,
                         boolean exists, String etag) throws IOException, InterruptedException {
        var builder = req(url, user, pass).header("Content-Type", "application/octet-stream");
        if (exists) {
            builder.header("If-Match", strongEtag(etag));
        } else {
            builder.header("If-None-Match", "*");
        }
        var response = http.send(
                builder.PUT(HttpRequest.BodyPublishers.ofByteArray(archive)).build(),
                HttpResponse.BodyHandlers.discarding()
        );
        if (response.statusCode() == 412) {
            throw new IOException("Remote snapshot changed (HTTP 412); download and preview again");
        }
        if (response.statusCode() != 200 && response.statusCode() != 201 && response.statusCode() != 204) {
            throw new IOException("Upload failed HTTP " + response.statusCode());
        }
        String putEtag = parseStrongEtag(response.headers().firstValue("ETag").orElse(null));
        if (putEtag != null) {
            return putEtag;
        }
        // PUT already succeeded remotely; fetch the resulting ETag on a best-effort basis without failing the upload.
        try {
            var head = http.send(
                    req(url, user, pass).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding()
            );
            if (head.statusCode() == 200 || head.statusCode() == 204) {
                String headEtag = parseStrongEtag(head.headers().firstValue("ETag").orElse(null));
                if (headEtag != null) {
                    return headEtag;
                }
            }
        } catch (IOException ignored) {
            // Remote upload succeeded; do not turn a post-upload HEAD error into a false failure.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "";
    }

    @Override
    public void close() {
        http.close();
    }
}
