package local.idea.webdav.sync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Stores local synchronization baselines, pre-apply backups, and apply results inside the IDE config directory.
 */
final class SyncStore {
    static final String STATUS_SUCCESS = "success";
    static final String STATUS_INTERRUPTED = "interrupted";
    static final String STATUS_FAILED = "failed";

    private static final String DIRECTORY = ".webdav-sync";
    private static final String RESULT = DIRECTORY + "/last-apply.properties";
    private static final int SCOPE_HASH_LENGTH = 16;

    private final Path rawRoot;
    private final Path root;

    record Context(String id) {
        Context {
            if (id == null || !id.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid synchronization context");
            }
        }

        static Context of(String url, String user) throws IOException {
            URI directory = WebDavClient.dirUri(url).normalize();
            int port = directory.getPort();
            if (port == -1) {
                port = directory.getScheme().equals("https") ? 443 : 80;
            }
            String location = directory.getScheme() + "://"
                    + directory.getHost().toLowerCase(Locale.ROOT)
                    + ":" + port + directory.getRawPath();
            String safeUser = user == null ? "" : user;
            return new Context(Snapshot.sha((location + "\0" + safeUser).getBytes(StandardCharsets.UTF_8)));
        }
    }

    record Result(String status, String detail, String backup, List<SyncCategory> skipped) {}

    private record Edit(String path, byte[] previous, byte[] next) {}

    SyncStore(Path config) throws IOException {
        rawRoot = config.toAbsolutePath().normalize();
        root = config.toRealPath();
    }

    Map<String, String> baseline(Context context) throws IOException {
        var raw = properties(baselinePath(context));
        var baseline = new TreeMap<String, String>();
        for (String path : raw.stringPropertyNames()) {
            if (SyncCategory.selectionCategory(path) == null) {
                Snapshot.path(path);
            }
            String value = raw.getProperty(path);
            if (!value.matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid local synchronization baseline");
            }
            baseline.put(path, value);
        }
        return baseline;
    }

    void recordUpload(Context context, Snapshot uploadedSelection, Set<SyncCategory> scope) throws IOException {
        writeBaseline(context, SyncPlan.advance(baseline(context), uploadedSelection.filtered(scope), scope, false));
    }

    void recordUnchanged(Context context, SyncPlan.Resolved plan) throws IOException {
        verifyBaseline(context, plan);
        if (!plan.changes().isEmpty()) {
            throw new IllegalArgumentException("The plan needs to be applied");
        }
        if (!plan.previousBaseline().equals(plan.nextBaseline())) {
            writeBaseline(context, plan.nextBaseline());
        }
        String marker = interruptionPath(context, plan.scope());
        Result interrupted = readResult(marker);
        String legacyMarker = legacyInterruptionPath(context, plan.scope());
        Result legacyInterrupted = interrupted == null ? readResultSafely(legacyMarker) : null;
        Result effectiveInterruption = interrupted != null ? interrupted : legacyInterrupted;
        Result last = readResult(RESULT);
        if (effectiveInterruption != null) {
            writeResult(RESULT, new Result(STATUS_SUCCESS, "", effectiveInterruption.backup(), plan.skippedActiveSchemes()));
            Files.deleteIfExists(safePath(marker));
            deleteIfExistsSafely(legacyMarker);
        } else if ((last != null && !STATUS_SUCCESS.equals(last.status())) || !plan.skippedActiveSchemes().isEmpty()) {
            writeResult(RESULT, new Result(STATUS_SUCCESS, "", "", plan.skippedActiveSchemes()));
        }
    }

    void verifyBaseline(Context context, SyncPlan.Resolved plan) throws IOException {
        if (!baseline(context).equals(plan.previousBaseline())) {
            throw new IOException("Synchronization baseline changed; start again");
        }
    }

    /**
     * Applies a resolved plan after final IDE save on normal exit. Refuses the entire plan if any expected target changed.
     */
    void applyOnExit(Context context, SyncPlan.Resolved plan,
                     Map<SyncCategory, ActiveSchemeSettings.State> active) throws IOException {
        String backup = "";
        String marker = interruptionPath(context, plan.scope());
        String legacyMarker = legacyInterruptionPath(context, plan.scope());
        Result priorInterruption = readResult(marker);
        if (priorInterruption == null) {
            priorInterruption = readResultSafely(legacyMarker);
        }
        var completed = new ArrayList<Edit>();
        boolean applying = false;
        boolean committed = false;
        try {
            verifyBaseline(context, plan);
            var names = new EnumMap<SyncCategory, String>(SyncCategory.class);
            active.forEach((category, state) -> names.put(category, state.current()));
            Snapshot local = new ConfigStore(root).exportSnapshot(null, plan.scope(), names);
            var finalFiles = new TreeMap<>(local.files);
            var edits = new ArrayList<Edit>();
            var skippedSet = EnumSet.noneOf(SyncCategory.class);
            skippedSet.addAll(plan.skippedActiveSchemes());
            var nextBaseline = new TreeMap<>(plan.nextBaseline());

            for (SyncCategory category : List.of(SyncCategory.KEYMAPS, SyncCategory.COLORS)) {
                if (plan.expectedActiveSchemes().containsKey(category)
                        && plan.changes().stream().anyMatch(change -> change.category() == category)
                        && !Objects.equals(plan.expectedActiveSchemes().get(category), names.get(category))) {
                    throw new IOException("Local active scheme changed; synchronize again: " + category.selectionEntry());
                }
            }

            for (SyncPlan.Change change : plan.changes()) {
                if (!Arrays.equals(SyncPlan.contents(local, change.path()), change.local())) {
                    throw new IOException("Local settings changed; synchronize again: " + Snapshot.asciiPath(change.path()));
                }
                if (change.selectionCategory() != null) {
                    continue;
                }
                if (change.cloud() == null) {
                    finalFiles.remove(change.path());
                } else {
                    finalFiles.put(change.path(), change.cloud());
                }
                edits.add(new Edit(change.path(), change.local(), change.cloud()));
            }

            Snapshot.rejectPathAliases(local.files.keySet(), finalFiles.keySet());

            for (SyncPlan.Change change : plan.changes()) {
                SyncCategory category = change.selectionCategory();
                if (category == null) {
                    continue;
                }
                ActiveSchemeSettings.State selection = active.get(category);
                if (selection == null) {
                    throw new IOException("Missing runtime scheme state for " + category.selectionEntry());
                }
                String name = new String(change.cloud(), StandardCharsets.UTF_8);
                Set<String> available = ActiveSchemeSettings.availableAfter(
                        category, selection.available(), local.files, finalFiles);
                if (!available.contains(name)) {
                    skippedSet.add(category);
                    String previous = plan.previousBaseline().get(change.path());
                    if (previous == null) {
                        nextBaseline.remove(change.path());
                    } else {
                        nextBaseline.put(change.path(), previous);
                    }
                    continue;
                }
                String option = optionPath(category, selection.file());
                byte[] previous = read(option, Snapshot.MAX_FILE);
                edits.add(new Edit(option, previous, ActiveSchemeSettings.patch(category, previous, name)));
            }

            for (Edit edit : edits) {
                verifyEdit(edit, edit.previous());
            }

            if (!edits.isEmpty()) {
                String createdBackup = DIRECTORY + "/backup-" + UUID.randomUUID() + ".zip";
                atomicWrite(createdBackup, local.encode());
                backup = createdBackup;
                writeResult(marker, new Result(STATUS_INTERRUPTED, "", backup, List.of()));
                applying = true;
                for (Edit edit : edits) {
                    verifyEdit(edit, edit.previous());
                    update(edit.path(), edit.next());
                    completed.add(edit);
                }
            }

            writeBaseline(context, nextBaseline);
            committed = true;
            String reportedBackup = backup.isEmpty() && priorInterruption != null ? priorInterruption.backup() : backup;
            writeResult(RESULT, new Result(STATUS_SUCCESS, "", reportedBackup, List.copyOf(skippedSet)));
            if (applying || priorInterruption != null) {
                Files.deleteIfExists(safePath(marker));
                deleteIfExistsSafely(legacyMarker);
            }
        } catch (Exception failure) {
            if (!committed) {
                for (Edit edit : completed.reversed()) {
                    try {
                        verifyEdit(edit, edit.next());
                        update(edit.path(), edit.previous());
                    } catch (IOException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                try {
                    String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
                    writeResult(RESULT, new Result(STATUS_FAILED, message, backup, List.of()));
                    if (applying && failure.getSuppressed().length == 0) {
                        if (priorInterruption == null) {
                            Files.deleteIfExists(safePath(marker));
                        } else {
                            writeResult(marker, priorInterruption);
                        }
                    }
                } catch (IOException statusFailure) {
                    failure.addSuppressed(statusFailure);
                }
            }
            if (failure instanceof IOException io) {
                throw io;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException("Could not apply settings on exit", failure);
        }
    }

    Result lastResult() throws IOException {
        String latest = null;
        long latestTime = -1;
        try (var markers = Files.newDirectoryStream(safePath(DIRECTORY), "applying-*.properties")) {
            for (Path marker : markers) {
                long modified = Files.getLastModifiedTime(marker, LinkOption.NOFOLLOW_LINKS).toMillis();
                if (modified < latestTime) {
                    continue;
                }
                latest = DIRECTORY + "/" + marker.getFileName();
                latestTime = modified;
            }
        } catch (NoSuchFileException ignored) {
            // No local synchronization state yet.
        }
        return readResult(latest == null ? RESULT : latest);
    }

    void dismissInterruptions() throws IOException {
        try (var markers = Files.newDirectoryStream(safePath(DIRECTORY), "applying-*.properties")) {
            for (Path marker : markers) {
                Files.deleteIfExists(safePath(DIRECTORY + "/" + marker.getFileName()));
            }
        } catch (NoSuchFileException ignored) {
            // Nothing to dismiss.
        }
    }

    private Result readResult(String path) throws IOException {
        var raw = properties(path);
        if (raw.isEmpty()) {
            return null;
        }
        String status = raw.getProperty("status");
        if (status == null || status.isBlank()) {
            status = STATUS_FAILED;
        }
        return new Result(
                status,
                raw.getProperty("detail", ""),
                raw.getProperty("backup", ""),
                List.copyOf(SyncCategory.parse(raw.getProperty("skipped", "")))
        );
    }

    private Result readResultSafely(String path) {
        try {
            return readResult(path);
        } catch (IOException ignored) {
            return null;
        }
    }

    private void deleteIfExistsSafely(String path) {
        try {
            Files.deleteIfExists(safePath(path));
        } catch (IOException ignored) {
            // Best-effort cleanup of legacy long marker filenames.
        }
    }

    void recordFailure(Exception error) {
        try {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            writeResult(RESULT, new Result(STATUS_FAILED, message, "", List.of()));
        } catch (IOException statusError) {
            error.addSuppressed(statusError);
        }
    }

    private String optionPath(SyncCategory category, Path platformPath) throws IOException {
        Path candidate = platformPath.toAbsolutePath().normalize();
        Path relative;
        if (candidate.startsWith(root)) {
            relative = root.relativize(candidate);
        } else if (candidate.startsWith(rawRoot)) {
            relative = rawRoot.relativize(candidate);
        } else {
            Path resolved = resolveExistingAncestor(candidate);
            if (!resolved.startsWith(root)) {
                throw new IOException("Scheme settings are outside the IDE configuration directory");
            }
            relative = root.relativize(resolved);
        }
        String path = relative.toString().replace('\\', '/');
        String expected = category == SyncCategory.KEYMAPS
                ? "options/[a-zA-Z0-9_-]+/keymap\\.xml"
                : "options/colors\\.scheme\\.xml";
        if (!path.matches(expected)) {
            throw new IOException("Unexpected scheme settings path");
        }
        safePath(path);
        return path;
    }

    private static Path resolveExistingAncestor(Path target) throws IOException {
        var missing = new ArrayDeque<Path>();
        Path current = target;
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            Path name = current.getFileName();
            if (name == null) {
                break;
            }
            missing.push(name);
            current = current.getParent();
        }
        if (current == null || !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            return target;
        }
        Path resolved = current.toRealPath();
        while (!missing.isEmpty()) {
            resolved = resolved.resolve(missing.pop());
        }
        return resolved.normalize();
    }

    private void verifyEdit(Edit edit, byte[] expected) throws IOException {
        if (!Arrays.equals(read(edit.path(), Snapshot.MAX_FILE), expected)) {
            throw new IOException("Local settings changed; synchronize again: " + Snapshot.asciiPath(edit.path()));
        }
    }

    private void update(String path, byte[] data) throws IOException {
        if (data == null) {
            Files.deleteIfExists(safePath(path));
        } else {
            atomicWrite(path, data);
        }
    }

    private static String baselinePath(Context context) {
        return DIRECTORY + "/" + context.id() + ".properties";
    }

    static String interruptionPath(Context context, Set<SyncCategory> scope) throws IOException {
        String scopeHash = Snapshot.sha(SyncCategory.serialize(scope).getBytes(StandardCharsets.UTF_8))
                .substring(0, SCOPE_HASH_LENGTH);
        return DIRECTORY + "/applying-" + context.id() + "-" + scopeHash + ".properties";
    }

    private static String legacyInterruptionPath(Context context, Set<SyncCategory> scope) {
        return DIRECTORY + "/applying-" + context.id() + "-" + SyncCategory.serialize(scope) + ".properties";
    }

    private void writeBaseline(Context context, Map<String, String> value) throws IOException {
        var raw = new Properties();
        raw.putAll(value);
        writeProperties(baselinePath(context), raw);
    }

    private void writeResult(String path, Result result) throws IOException {
        var raw = new Properties();
        raw.setProperty("status", result.status() == null ? STATUS_FAILED : result.status());
        raw.setProperty("detail", result.detail() == null ? "" : result.detail());
        raw.setProperty("backup", result.backup() == null ? "" : result.backup());
        raw.setProperty(
                "skipped",
                result.skipped().isEmpty() ? "" : SyncCategory.serialize(EnumSet.copyOf(result.skipped()))
        );
        writeProperties(path, raw);
    }

    private Properties properties(String path) throws IOException {
        var result = new Properties();
        byte[] bytes = read(path, Snapshot.MAX_ARCHIVE);
        if (bytes != null) {
            try {
                result.load(new ByteArrayInputStream(bytes));
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid local synchronization state", error);
            }
        }
        return result;
    }

    private void writeProperties(String path, Properties properties) throws IOException {
        var bytes = new ByteArrayOutputStream();
        properties.store(bytes, null);
        atomicWrite(path, bytes.toByteArray());
    }

    private byte[] read(String path, int limit) throws IOException {
        Path target = safePath(path);
        try {
            if (!Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
                throw new IOException("Not a regular settings file: " + Snapshot.asciiPath(path));
            }
            try (var in = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
                return Snapshot.bounded(in, limit);
            }
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private void atomicWrite(String path, byte[] data) throws IOException {
        Path target = safePath(path);
        Files.createDirectories(target.getParent());
        safePath(path);
        Path temp = Files.createTempFile(target.getParent(), ".webdav-sync-", ".tmp");
        try {
            try (var file = FileChannel.open(temp, StandardOpenOption.WRITE);
                 var out = Channels.newOutputStream(file)) {
                out.write(data);
                file.force(true);
            }
            Files.move(temp, safePath(path), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private Path safePath(String relative) throws IOException {
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IOException("Path outside allowed directory");
        }
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            try {
                var attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || !current.toRealPath().equals(current)) {
                    throw new IOException("Symbolic links and redirected paths are not supported: " + Snapshot.asciiPath(relative));
                }
                if (!current.equals(path) && !attributes.isDirectory()) {
                    throw new IOException("Invalid directory: " + Snapshot.asciiPath(relative));
                }
            } catch (NoSuchFileException missing) {
                break;
            }
        }
        return path;
    }
}
