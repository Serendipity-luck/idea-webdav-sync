package local.idea.webdav.sync;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Collects supported settings from the IDE configuration directory and exports standalone archives.
 */
public final class ConfigStore {
    private final Path configDir;

    public ConfigStore(Path configDir) {
        this.configDir = configDir.toAbsolutePath().normalize();
    }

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
        var selectedSchemes = new EnumMap<SyncCategory, String>(SyncCategory.class);
        activeSchemes.forEach((category, name) -> {
            if (scope.contains(category)) {
                selectedSchemes.put(category, name);
            }
        });
        int metadataEntries = 1 + selectedSchemes.size() + (scope.contains(SyncCategory.PLUGINS) && plugins != null ? 1 : 0);
        int maxSettingsFiles = Snapshot.MAX_ENTRIES - metadataEntries;

        Map<String, byte[]> files = new TreeMap<>();
        var visitor = new SimpleFileVisitor<Path>() {
            private int total;

            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (!directory.toRealPath().equals(realConfigDir.resolve(configDir.relativize(directory)))) {
                    throw new IOException("Redirected settings directory refused");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                String relative = configDir.relativize(file).toString().replace('\\', '/');
                if (attributes.isSymbolicLink()) {
                    throw new IOException("Symbolic link refused: " + Snapshot.asciiPath(relative));
                }
                if (file.getParent().equals(configDir)) {
                    throw new IOException("Invalid configuration directory: " + Snapshot.asciiPath(relative));
                }
                if (!Snapshot.supportedFile(relative)) {
                    return FileVisitResult.CONTINUE;
                }
                if (!attributes.isRegularFile()) {
                    throw new IOException("Not a regular settings file: " + Snapshot.asciiPath(relative));
                }
                Snapshot.path(relative);
                if (files.size() >= maxSettingsFiles) {
                    throw new IOException("Too many settings files");
                }
                try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] contents = Snapshot.bounded(in, Snapshot.MAX_FILE);
                    total += contents.length;
                    if (total > Snapshot.MAX_TOTAL) {
                        throw new IOException("Settings exceed size limit");
                    }
                    files.put(relative, contents);
                }
                return FileVisitResult.CONTINUE;
            }
        };

        for (SyncCategory category : scope) {
            if (category == SyncCategory.PLUGINS) {
                continue;
            }
            Path directory = safeResolve(category.root);
            try {
                var attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink()) {
                    throw new IOException("Symbolic link refused: " + category.root);
                }
                if (!attributes.isDirectory()) {
                    throw new IOException("Invalid configuration directory: " + category.root);
                }
            } catch (NoSuchFileException e) {
                // Only treat a missing category directory as empty if the IDE configuration directory still exists.
                if (!Files.readAttributes(configDir, BasicFileAttributes.class).isDirectory()) {
                    throw e;
                }
                continue;
            }
            Files.walkFileTree(directory, visitor);
        }

        return new Snapshot(files, scope.contains(SyncCategory.PLUGINS) ? plugins : null, selectedSchemes).validate();
    }

    public UploadPreview previewUpload(WebDavClient.RemoteState remote, String plugins,
                                       Set<SyncCategory> scope) throws IOException {
        return previewUpload(remote, plugins, scope, Map.of());
    }

    public UploadPreview previewUpload(WebDavClient.RemoteState remote, String plugins,
                                       Set<SyncCategory> scope,
                                       Map<SyncCategory, String> activeSchemes) throws IOException {
        return new UploadPreview(remote, exportSnapshot(plugins, scope, activeSchemes), scope);
    }

    public void saveArchive(Path target, byte[] archive) throws IOException {
        Path path = target.toAbsolutePath().normalize();
        if (path.getParent() == null || path.startsWith(configDir)) {
            throw new IOException("Choose a location outside the IDE configuration directory");
        }
        Path parent = path.getParent().toRealPath();
        Path realConfig = Files.exists(configDir) ? configDir.toRealPath() : configDir;
        if (parent.startsWith(realConfig)) {
            throw new IOException("Choose a location outside the IDE configuration directory");
        }
        Path destination = parent.resolve(path.getFileName());
        var out = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW);
        try (out) {
            out.write(archive);
        } catch (IOException e) {
            // Only clean up a file created by this call; opening the stream fails if destination already exists.
            try {
                Files.deleteIfExists(destination);
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
    }

    private Path safeResolve(String rel) throws IOException {
        Path p = configDir.resolve(rel).toAbsolutePath().normalize();
        if (!p.startsWith(configDir)) {
            throw new IOException("Path outside allowed directory");
        }
        return p;
    }
}
