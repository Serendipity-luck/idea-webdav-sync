package sync;

import java.io.IOException;
import java.util.*;

/** 云端变更清单和确认上传时使用的同一份已校验 ZIP。 */
public final class UploadPreview {
    private final byte[] archive;
    private final boolean remoteExists;
    private final String remoteEtag;
    private final String remotePlugins;
    private final List<String> added;
    private final List<String> modified;
    private final List<String> deleted;
    private final List<SyncCategory> clearedCategories;

    UploadPreview(WebDavClient.RemoteState remote, Snapshot local, Set<SyncCategory> scope) throws IOException {
        remoteExists = remote.exists();
        remoteEtag = remote.etag();
        Snapshot before = remoteExists ? remote.snapshot() : new Snapshot(Map.of(), null);
        Snapshot after = before.replacing(local, scope);
        archive = after.encode();
        remotePlugins = scope.contains(SyncCategory.PLUGINS) ? before.plugins : null;

        var additions = new ArrayList<String>();
        var modifications = new ArrayList<String>();
        var deletions = new ArrayList<String>();
        after.files.forEach((path, contents) -> {
            byte[] previous = before.files.get(path);
            if (previous == null) additions.add(path);
            else if (!Arrays.equals(previous, contents)) modifications.add(path);
        });
        before.files.keySet().forEach(path -> {
            if (!after.files.containsKey(path)) deletions.add(path);
        });
        if (!Objects.equals(before.plugins, after.plugins)) {
            if (before.plugins == null) additions.add(SyncCategory.PLUGINS.root);
            else if (after.plugins == null) deletions.add(SyncCategory.PLUGINS.root);
            else modifications.add(SyncCategory.PLUGINS.root);
        }
        added = List.copyOf(additions);
        modified = List.copyOf(modifications);
        deleted = List.copyOf(deletions);

        var remaining = EnumSet.noneOf(SyncCategory.class);
        after.files.keySet().forEach(path -> remaining.add(SyncCategory.ofPath(path)));
        if (after.plugins != null) remaining.add(SyncCategory.PLUGINS);
        var cleared = EnumSet.noneOf(SyncCategory.class);
        deletions.forEach(path -> cleared.add(SyncCategory.ofPath(path)));
        cleared.removeAll(remaining);
        clearedCategories = List.copyOf(cleared);
    }

    public boolean remoteExists() { return remoteExists; }
    public String remotePlugins() { return remotePlugins; }
    public List<String> added() { return added; }
    public List<String> modified() { return modified; }
    public List<String> deleted() { return deleted; }
    public List<SyncCategory> clearedCategories() { return clearedCategories; }

    public String upload(WebDavClient client, String url, String user, String pass) throws IOException, InterruptedException {
        return client.uploadArchive(url, user, pass, archive, remoteExists, remoteEtag);
    }
}
