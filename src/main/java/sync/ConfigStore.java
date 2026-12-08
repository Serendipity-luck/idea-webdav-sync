package sync;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.stream.Stream;

/** 在 IDE 配置目录中采集受支持的设置，并将设置包导出到独立文件。 */
public final class ConfigStore {
    private final Path configDir;
    public ConfigStore(Path configDir) { this.configDir = configDir.toAbsolutePath().normalize(); }
    public Snapshot exportSnapshot(String plugins) throws IOException {
        return exportSnapshot(plugins, EnumSet.allOf(SyncCategory.class));
    }
    public Snapshot exportSnapshot(String plugins, Set<SyncCategory> scope) throws IOException {
        return exportSnapshot(plugins, scope, Map.of());
    }
    public Snapshot exportSnapshot(String plugins, Set<SyncCategory> scope,
                                   Map<SyncCategory, String> activeSchemes) throws IOException {
        SyncCategory.requireSelection(scope);
        Path realConfigDir = configDir.toRealPath();
        Map<String, byte[]> files = new TreeMap<>();
        var visitor = new SimpleFileVisitor<Path>() {
            private int total;

            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (!directory.toRealPath().equals(realConfigDir.resolve(configDir.relativize(directory))))
                    throw new IOException("Redirected settings directory refused");
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                String relative = configDir.relativize(file).toString().replace('\\', '/');
                if (attributes.isSymbolicLink()) throw new IOException("Symbolic link refused: " + relative);
                if (file.getParent().equals(configDir)) throw new IOException("Invalid configuration directory: " + relative);
                if (!Snapshot.supportedFile(relative)) return FileVisitResult.CONTINUE;
                if (!attributes.isRegularFile()) throw new IOException("Not a regular settings file: " + relative);
                Snapshot.path(relative);
                if (files.size() >= Snapshot.MAX_ENTRIES) throw new IOException("Too many settings files");
                try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] contents = Snapshot.bounded(in, Snapshot.MAX_FILE);
                    total += contents.length;
                    if (total > Snapshot.MAX_TOTAL) throw new IOException("Settings exceed size limit");
                    files.put(relative, contents);
                }
                return FileVisitResult.CONTINUE;
            }
        };
        for (SyncCategory category : scope) {
            if (category == SyncCategory.PLUGINS) continue;
            Path directory = safeResolve(category.root);
            try {
                var attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink()) throw new IOException("Symbolic link refused: " + category.root);
                if (!attributes.isDirectory()) throw new IOException("Invalid configuration directory: " + category.root);
            } catch (NoSuchFileException e) {
                // 仅在确认 IDE 配置目录仍存在时，才把缺失的类别视为空。
                if (!Files.readAttributes(configDir, BasicFileAttributes.class).isDirectory()) throw e;
                continue;
            }
            Files.walkFileTree(directory, visitor);
        }
        var selectedSchemes = new EnumMap<SyncCategory, String>(SyncCategory.class);
        activeSchemes.forEach((category, name) -> { if (scope.contains(category)) selectedSchemes.put(category, name); });
        return Snapshot.decode(new Snapshot(files, scope.contains(SyncCategory.PLUGINS) ? plugins : null, selectedSchemes).encode());
    }

    public UploadPreview previewUpload(WebDavClient.RemoteState remote, String plugins, Set<SyncCategory> scope) throws IOException {
        return new UploadPreview(remote, exportSnapshot(plugins, scope), scope);
    }

    public void saveArchive(Path target, byte[] archive) throws IOException {
        Path path = target.toAbsolutePath().normalize();
        if (path.getParent() == null || path.startsWith(configDir)) {
            throw new IOException("Choose a location outside the IDE configuration directory");
        }
        Path parent = path.getParent().toRealPath();
        if (parent.startsWith(configDir.toRealPath())) {
            throw new IOException("Choose a location outside the IDE configuration directory");
        }
        Path destination = parent.resolve(path.getFileName());
        var out = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW);
        try (out) {
            out.write(archive);
        } catch (IOException e) {
            // 只清理由本次操作创建的文件。目标已存在时，打开输出流就会失败。
            try {
                Files.deleteIfExists(destination);
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
    }
    public Path backupPath() throws IOException { return safeResolve("webdav-sync-backup.zip"); }
    public void applyWithBackup(Snapshot s) throws IOException {
        Files.createDirectories(configDir);
        byte[] backup = exportSnapshot("").encode();
        Path tmp = safeResolve("webdav-sync-backup.zip.tmp");
        Files.write(tmp, backup);
        Files.move(tmp, backupPath(), StandardCopyOption.REPLACE_EXISTING);
        writeRaw(s);
    }
    public void rollback() throws IOException {
        Path b = backupPath();
        if (!Files.isRegularFile(b) || Files.isSymbolicLink(b)) throw new IOException("No local backup available");
        writeRaw(Snapshot.decode(Files.readAllBytes(b)));
    }
    private void writeRaw(Snapshot s) throws IOException {
        Set<Path> keep = new HashSet<>();
        for (var e : s.files.entrySet()) {
            Snapshot.path(e.getKey());
            Path target = safeResolve(e.getKey());
            for (Path cur = configDir.relativize(target), acc = configDir; cur.getNameCount() > 1; cur = cur.subpath(1, cur.getNameCount())) {
                acc = acc.resolve(cur.getName(0));
                if (Files.isSymbolicLink(acc)) throw new IOException("Refusing symbolic link directory");
            }
            if (Files.isSymbolicLink(target)) throw new IOException("Refusing symbolic link overwrite");
            Files.createDirectories(target.getParent());
            Files.write(target, e.getValue());
            keep.add(target);
        }
        for (String root : Snapshot.ROOTS) {
            Path dir = safeResolve(root);
            if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) continue;
            try (Stream<Path> st = Files.walk(dir)) {
                for (Path p : (Iterable<Path>) st::iterator) {
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Snapshot.supportedFile(configDir.relativize(p).toString().replace('\\', '/')) && !keep.contains(p.toAbsolutePath().normalize())) Files.delete(p);
                }
            }
        }
    }
    private Path safeResolve(String rel) throws IOException {
        Path p = configDir.resolve(rel).toAbsolutePath().normalize();
        if (!p.startsWith(configDir)) throw new IOException("Path outside allowed directory");
        return p;
    }
}
