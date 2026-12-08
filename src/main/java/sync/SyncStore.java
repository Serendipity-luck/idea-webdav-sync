package sync;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** 将同步基线与自动应用前的备份保存在当前 IDE 配置目录内。 */
final class SyncStore {
    private static final String DIRECTORY = ".webdav-sync";
    private static final String RESULT = DIRECTORY + "/last-apply.properties";
    private final Path root;

    record Context(String id) {
        Context {
            if (!id.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid synchronization context");
        }
        static Context of(String url, String user) throws IOException {
            URI directory = WebDavClient.dirUri(url).normalize();
            int port = directory.getPort();
            if (port == -1) port = directory.getScheme().equals("https") ? 443 : 80;
            String location = directory.getScheme() + "://" + directory.getHost().toLowerCase(Locale.ROOT) +
                    ":" + port + directory.getRawPath();
            return new Context(Snapshot.sha((location + "\0" + user).getBytes(StandardCharsets.UTF_8)));
        }
    }

    record Result(String status, String detail, String backup, List<SyncCategory> skipped) {}
    private record Edit(String path, byte[] previous, byte[] next) {}

    SyncStore(Path config) throws IOException {
        root = config.toRealPath();
    }

    Map<String, String> baseline(Context context) throws IOException {
        var raw = properties(baselinePath(context));
        var baseline = new TreeMap<String, String>();
        for (String path : raw.stringPropertyNames()) {
            if (SyncCategory.selectionCategory(path) == null) Snapshot.path(path);
            String value = raw.getProperty(path);
            if (!value.matches("[0-9a-f]{64}")) throw new IOException("Invalid local synchronization baseline");
            baseline.put(path, value);
        }
        return baseline;
    }

    void recordUpload(Context context, Snapshot uploadedSelection, Set<SyncCategory> scope) throws IOException {
        writeBaseline(context, SyncPlan.advance(baseline(context), uploadedSelection.filtered(scope), scope, false));
    }

    void recordUnchanged(Context context, SyncPlan.Resolved plan) throws IOException {
        verifyBaseline(context, plan);
        if (!plan.changes().isEmpty()) throw new IllegalArgumentException("The plan needs to be applied");
        if (!plan.previousBaseline().equals(plan.nextBaseline())) writeBaseline(context, plan.nextBaseline());
        String marker = interruptionPath(context, plan.scope());
        Result interrupted = readResult(marker);
        if (interrupted != null) {
            writeResult(RESULT, new Result("success", "", interrupted.backup(), List.of()));
            Files.deleteIfExists(safePath(marker));
        }
    }

    void verifyBaseline(Context context, SyncPlan.Resolved plan) throws IOException {
        if (!baseline(context).equals(plan.previousBaseline())) throw new IOException("Synchronization baseline changed; start again");
    }

    /** 在正常退出已完成保存之后执行。任一预期目标发生变化时，拒绝整个计划。 */
    void applyOnExit(Context context, SyncPlan.Resolved plan, Map<SyncCategory, ActiveSchemeSettings.State> active) throws IOException {
        String backup = "";
        String marker = interruptionPath(context, plan.scope());
        Result priorInterruption = readResult(marker);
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
            var skipped = new ArrayList<SyncCategory>();
            var nextBaseline = new TreeMap<>(plan.nextBaseline());
            for (SyncCategory category : List.of(SyncCategory.KEYMAPS, SyncCategory.COLORS)) {
                if (plan.expectedActiveSchemes().containsKey(category) &&
                        plan.changes().stream().anyMatch(change -> change.category() == category) &&
                        !Objects.equals(plan.expectedActiveSchemes().get(category), names.get(category)))
                    throw new IOException("Local active scheme changed; synchronize again: " + category.selectionEntry());
            }
            for (SyncPlan.Change change : plan.changes()) {
                if (!Arrays.equals(SyncPlan.contents(local, change.path()), change.local()))
                    throw new IOException("Local settings changed; synchronize again: " + change.path());
                if (change.selectionCategory() != null) continue;
                if (change.cloud() == null) finalFiles.remove(change.path());
                else finalFiles.put(change.path(), change.cloud());
                edits.add(new Edit(change.path(), change.local(), change.cloud()));
            }
            rejectPathAliases(local.files.keySet(), finalFiles.keySet());
            for (SyncPlan.Change change : plan.changes()) {
                SyncCategory category = change.selectionCategory();
                if (category == null) continue;
                ActiveSchemeSettings.State selection = active.get(category);
                String name = new String(change.cloud(), StandardCharsets.UTF_8);
                var available = new HashSet<>(selection.available());
                available.removeAll(ActiveSchemeSettings.fileNames(local.files, category));
                available.addAll(ActiveSchemeSettings.fileNames(finalFiles, category));
                if (!available.contains(name)) {
                    skipped.add(category);
                    String previous = plan.previousBaseline().get(change.path());
                    if (previous == null) nextBaseline.remove(change.path());
                    else nextBaseline.put(change.path(), previous);
                    continue;
                }
                String option = optionPath(category, selection.file());
                byte[] previous = read(option, Snapshot.MAX_FILE);
                edits.add(new Edit(option, previous, ActiveSchemeSettings.patch(category, previous, name)));
            }
            for (Edit edit : edits) verifyEdit(edit, edit.previous());
            if (!edits.isEmpty()) {
                backup = DIRECTORY + "/backup-" + UUID.randomUUID() + ".zip";
                atomicWrite(backup, local.encode());
                writeResult(marker, new Result("interrupted", "", backup, List.of()));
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
            writeResult(RESULT, new Result("success", "", reportedBackup, skipped));
            if (applying || (priorInterruption != null && skipped.isEmpty())) Files.deleteIfExists(safePath(marker));
        } catch (IOException failure) {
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
                    writeResult(RESULT, new Result("failed", failure.getMessage(), backup, List.of()));
                    if (applying && failure.getSuppressed().length == 0) {
                        if (priorInterruption == null) Files.deleteIfExists(safePath(marker));
                        else writeResult(marker, priorInterruption);
                    }
                } catch (IOException statusFailure) {
                    failure.addSuppressed(statusFailure);
                }
            }
            throw failure;
        }
    }

    Result lastResult() throws IOException {
        String latest = null;
        long latestTime = -1;
        try (var markers = Files.newDirectoryStream(safePath(DIRECTORY), "applying-*.properties")) {
            for (Path marker : markers) {
                long modified = Files.getLastModifiedTime(marker, LinkOption.NOFOLLOW_LINKS).toMillis();
                if (modified < latestTime) continue;
                latest = DIRECTORY + "/" + marker.getFileName();
                latestTime = modified;
            }
        } catch (NoSuchFileException ignored) {
            // 尚无本机同步记录。
        }
        return readResult(latest == null ? RESULT : latest);
    }

    private Result readResult(String path) throws IOException {
        var raw = properties(path);
        if (raw.isEmpty()) return null;
        return new Result(raw.getProperty("status"), raw.getProperty("detail", ""), raw.getProperty("backup", ""),
                List.copyOf(SyncCategory.parse(raw.getProperty("skipped", ""))));
    }

    void recordFailure(Exception error) {
        try {
            writeResult(RESULT, new Result("failed", error.getMessage(), "", List.of()));
        } catch (IOException statusError) {
            error.addSuppressed(statusError);
        }
    }

    private String optionPath(SyncCategory category, Path platformPath) throws IOException {
        Path candidate = platformPath.toAbsolutePath().normalize();
        if (!candidate.startsWith(root)) throw new IOException("Scheme settings are outside the IDE configuration directory");
        String path = root.relativize(candidate).toString().replace('\\', '/');
        String expected = category == SyncCategory.KEYMAPS ? "options/[a-zA-Z0-9_-]+/keymap\\.xml"
                : "options/colors\\.scheme\\.xml";
        if (!path.matches(expected)) throw new IOException("Unexpected scheme settings path");
        return path;
    }

    private static void rejectPathAliases(Set<String> previous, Set<String> next) throws IOException {
        var combined = new HashSet<>(previous);
        combined.addAll(next);
        var known = new HashMap<String, String>();
        for (String path : combined) {
            var prefix = new StringBuilder();
            for (String part : path.split("/")) {
                if (!prefix.isEmpty()) prefix.append('/');
                prefix.append(part);
                String original = prefix.toString();
                String existing = known.putIfAbsent(original.toLowerCase(Locale.ROOT), original);
                if (existing != null && !existing.equals(original))
                    throw new IOException("Case-insensitive settings path collision: " + original);
            }
        }
    }

    private void verifyEdit(Edit edit, byte[] expected) throws IOException {
        if (!Arrays.equals(read(edit.path(), Snapshot.MAX_FILE), expected))
            throw new IOException("Local settings changed; synchronize again: " + edit.path());
    }

    private void update(String path, byte[] data) throws IOException {
        if (data == null) Files.deleteIfExists(safePath(path));
        else atomicWrite(path, data);
    }

    private static String baselinePath(Context context) { return DIRECTORY + "/" + context.id() + ".properties"; }

    private static String interruptionPath(Context context, Set<SyncCategory> scope) {
        return DIRECTORY + "/applying-" + context.id() + "-" + SyncCategory.serialize(scope) + ".properties";
    }

    private void writeBaseline(Context context, Map<String, String> value) throws IOException {
        var raw = new Properties();
        raw.putAll(value);
        writeProperties(baselinePath(context), raw);
    }

    private void writeResult(String path, Result result) throws IOException {
        var raw = new Properties();
        raw.setProperty("status", result.status());
        raw.setProperty("detail", result.detail() == null ? "" : result.detail());
        raw.setProperty("backup", result.backup());
        raw.setProperty("skipped", result.skipped().isEmpty() ? "" : SyncCategory.serialize(EnumSet.copyOf(result.skipped())));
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
            if (!Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile())
                throw new IOException("Not a regular settings file: " + path);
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
            try (var file = java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE);
                 var out = java.nio.channels.Channels.newOutputStream(file)) {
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
        if (!path.startsWith(root) || path.equals(root)) throw new IOException("Path outside allowed directory");
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            try {
                var attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || !current.toRealPath().equals(current))
                    throw new IOException("Symbolic links and redirected paths are not supported: " + relative);
                if (!current.equals(path) && !attributes.isDirectory()) throw new IOException("Invalid directory: " + relative);
            } catch (NoSuchFileException missing) {
                break;
            }
        }
        return path;
    }
}
