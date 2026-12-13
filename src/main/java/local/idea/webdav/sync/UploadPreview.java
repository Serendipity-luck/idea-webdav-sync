package local.idea.webdav.sync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Describes pending remote changes and holds the exact validated ZIP archive committed on upload.
 */
public final class UploadPreview {
    private final byte[] archive;
    private final boolean remoteExists;
    private final String remoteEtag;
    private final String remotePlugins;
    private final List<String> added;
    private final List<String> modified;
    private final List<String> deleted;
    private final List<SyncCategory> clearedCategories;
    private final Snapshot uploadedSelection;

    UploadPreview(WebDavClient.RemoteState remote, Snapshot local, Set<SyncCategory> scope) throws IOException {
        remoteExists = remote.exists();
        remoteEtag = remote.etag();
        Snapshot before = remoteExists ? remote.snapshot() : new Snapshot(Map.of(), null);
        Snapshot after = before.replacing(local, scope);
        archive = after.encode();
        uploadedSelection = after.filtered(scope);
        remotePlugins = scope.contains(SyncCategory.PLUGINS) ? before.plugins : null;

        var additions = new ArrayList<String>();
        var modifications = new ArrayList<String>();
        var deletions = new ArrayList<String>();
        after.files.forEach((path, contents) -> {
            byte[] previous = before.files.get(path);
            if (previous == null) {
                additions.add(path);
            } else if (!Arrays.equals(previous, contents)) {
                modifications.add(path);
            }
        });
        before.files.keySet().forEach(path -> {
            if (!after.files.containsKey(path)) {
                deletions.add(path);
            }
        });
        if (!Objects.equals(before.plugins, after.plugins)) {
            if (before.plugins == null) {
                additions.add(SyncCategory.PLUGINS.root);
            } else if (after.plugins == null) {
                deletions.add(SyncCategory.PLUGINS.root);
            } else {
                modifications.add(SyncCategory.PLUGINS.root);
            }
        }
        for (SyncCategory category : List.of(SyncCategory.KEYMAPS, SyncCategory.COLORS)) {
            String oldScheme = before.activeSchemes.get(category);
            String newScheme = after.activeSchemes.get(category);
            if (Objects.equals(oldScheme, newScheme)) {
                continue;
            }
            if (oldScheme == null) {
                additions.add(category.selectionEntry());
            } else if (newScheme == null) {
                deletions.add(category.selectionEntry());
            } else {
                modifications.add(category.selectionEntry());
            }
        }
        added = List.copyOf(additions);
        modified = List.copyOf(modifications);
        deleted = List.copyOf(deletions);

        var remaining = EnumSet.noneOf(SyncCategory.class);
        after.files.keySet().forEach(path -> remaining.add(SyncCategory.ofPath(path)));
        if (after.plugins != null) {
            remaining.add(SyncCategory.PLUGINS);
        }
        var cleared = EnumSet.noneOf(SyncCategory.class);
        deletions.forEach(path -> {
            SyncCategory category = SyncCategory.ofPath(path);
            if (category != null) {
                cleared.add(category);
            }
        });
        cleared.removeAll(remaining);
        clearedCategories = List.copyOf(cleared);
    }

    public boolean remoteExists() {
        return remoteExists;
    }

    public String remotePlugins() {
        return remotePlugins;
    }

    public List<String> added() {
        return added;
    }

    public List<String> modified() {
        return modified;
    }

    public List<String> deleted() {
        return deleted;
    }

    public List<SyncCategory> clearedCategories() {
        return clearedCategories;
    }

    public Snapshot uploadedSelection() {
        return uploadedSelection;
    }

    public String upload(WebDavClient client, String url, String user, String pass)
            throws IOException, InterruptedException {
        return client.uploadArchive(url, user, pass, archive, remoteExists, remoteEtag);
    }
}
