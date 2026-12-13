package local.idea.webdav.sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Three-way comparison against the last processed remote fingerprint.
 * Active scheme entries absent from legacy snapshots are left untouched.
 */
public final class SyncPlan {
    public enum Choice { LOCAL, CLOUD }

    public record Change(String path, byte[] local, byte[] cloud, boolean risksActiveSelection) {
        public SyncCategory selectionCategory() {
            return SyncCategory.selectionCategory(path);
        }

        SyncCategory category() {
            return selectionCategory() == null ? SyncCategory.ofPath(path) : selectionCategory();
        }
    }

    public record Resolved(
            Set<SyncCategory> scope,
            List<Change> changes,
            Map<String, String> previousBaseline,
            Map<String, String> nextBaseline,
            Map<SyncCategory, String> expectedActiveSchemes,
            List<SyncCategory> skippedActiveSchemes
    ) {}

    private final List<Change> automatic = new ArrayList<>();
    private final List<Change> conflicts = new ArrayList<>();
    private final List<SyncCategory> skippedActiveSchemes;
    private final Set<SyncCategory> scope;
    private final Map<String, String> previousBaseline;
    private final Map<String, String> nextBaseline;
    private final Map<SyncCategory, String> expectedActiveSchemes;
    private final String cloudPlugins;

    public SyncPlan(Snapshot local, Snapshot cloud, Set<SyncCategory> scope,
                    Map<String, String> baseline) throws IOException {
        this(local, cloud, scope, baseline, Map.of());
    }

    public SyncPlan(Snapshot local, Snapshot cloud, Set<SyncCategory> scope,
                    Map<String, String> baseline,
                    Map<SyncCategory, Set<String>> availableSchemes) throws IOException {
        this.scope = Set.copyOf(scope);
        previousBaseline = Map.copyOf(baseline);
        local = local.filtered(scope);
        cloud = cloud.filtered(scope);
        Snapshot.rejectPathAliases(local.files.keySet(), cloud.files.keySet());
        cloudPlugins = cloud.plugins;
        expectedActiveSchemes = local.activeSchemes;

        var unavailable = EnumSet.noneOf(SyncCategory.class);
        for (var entry : cloud.activeSchemes.entrySet()) {
            SyncCategory category = entry.getKey();
            if (!availableSchemes.containsKey(category)) {
                continue;
            }
            String cloudScheme = entry.getValue();
            if (Objects.equals(cloudScheme, local.activeSchemes.get(category))) {
                continue;
            }
            Set<String> possible = ActiveSchemeSettings.availableAfter(
                    category, availableSchemes.get(category), local.files, cloud.files);
            possible.addAll(ActiveSchemeSettings.fileNames(local.files, category));
            if (!possible.contains(cloudScheme)) {
                unavailable.add(category);
            }
        }
        skippedActiveSchemes = List.copyOf(unavailable);

        var computedBaseline = new TreeMap<>(advance(baseline, cloud, scope, true));
        for (SyncCategory skipped : unavailable) {
            String entry = skipped.selectionEntry();
            String previous = baseline.get(entry);
            if (previous == null) {
                computedBaseline.remove(entry);
            } else {
                computedBaseline.put(entry, previous);
            }
        }
        nextBaseline = Collections.unmodifiableMap(computedBaseline);

        var candidates = new TreeSet<>(local.files.keySet());
        candidates.addAll(cloud.files.keySet());
        for (SyncCategory category : cloud.activeSchemes.keySet()) {
            if (!unavailable.contains(category)) {
                candidates.add(category.selectionEntry());
            }
        }

        for (String path : candidates) {
            byte[] localContents = contents(local, path);
            byte[] cloudContents = contents(cloud, path);
            if (Arrays.equals(localContents, cloudContents)) {
                continue;
            }
            String base = baseline.get(path);
            String cloudHash = fingerprint(cloudContents);
            if (Objects.equals(base, cloudHash)) {
                continue;
            }
            var change = new Change(path, localContents, cloudContents, false);
            if (Objects.equals(base, fingerprint(localContents))) {
                automatic.add(change);
            } else {
                conflicts.add(change);
            }
        }
        protectActiveSchemes(local, cloud, availableSchemes);
    }

    public List<Change> conflicts() {
        return List.copyOf(conflicts);
    }

    public List<SyncCategory> skippedActiveSchemes() {
        return skippedActiveSchemes;
    }

    public String cloudPlugins() {
        return cloudPlugins;
    }

    public Resolved resolve(Map<String, Choice> choices) {
        var changes = new ArrayList<>(automatic);
        for (Change conflict : conflicts) {
            Choice choice = choices.get(conflict.path());
            if (choice == null) {
                throw new IllegalArgumentException("Resolve every conflict before applying settings");
            }
            if (choice == Choice.CLOUD) {
                changes.add(conflict);
            }
        }
        return new Resolved(
                scope,
                List.copyOf(changes),
                previousBaseline,
                nextBaseline,
                expectedActiveSchemes,
                skippedActiveSchemes
        );
    }

    private void protectActiveSchemes(Snapshot local, Snapshot cloud,
                                      Map<SyncCategory, Set<String>> availableSchemes) throws IOException {
        if (local.activeSchemes.isEmpty()) {
            return;
        }
        var certainFiles = new TreeMap<>(local.files);
        for (Change change : conflicts) {
            certainFiles.remove(change.path());
        }
        for (Change change : automatic) {
            if (change.selectionCategory() != null) {
                continue;
            }
            if (change.cloud() == null) {
                certainFiles.remove(change.path());
            } else {
                certainFiles.put(change.path(), change.cloud());
            }
        }
        for (var selection : local.activeSchemes.entrySet()) {
            SyncCategory category = selection.getKey();
            String current = selection.getValue();
            Set<String> localFiles = ActiveSchemeSettings.fileNames(local.files, category);
            if (!localFiles.contains(current)) {
                continue;
            }
            Set<String> guaranteed = ActiveSchemeSettings.availableAfter(
                    category,
                    availableSchemes.getOrDefault(category, Set.of()),
                    local.files,
                    certainFiles
            );
            String cloudSelection = cloud.activeSchemes.get(category);
            boolean safeAlternative = cloudSelection != null
                    && guaranteed.contains(cloudSelection)
                    && automatic.stream().anyMatch(change -> change.selectionCategory() == category);
            if (guaranteed.contains(current) || safeAlternative) {
                continue;
            }
            var protectedChanges = new ArrayList<Change>();
            for (Change change : automatic) {
                if (risksSelection(change, category, current)) {
                    protectedChanges.add(change);
                }
            }
            for (int i = 0; i < conflicts.size(); i++) {
                Change change = conflicts.get(i);
                if (risksSelection(change, category, current)) {
                    conflicts.set(i, warned(change));
                }
            }
            automatic.removeAll(protectedChanges);
            protectedChanges.stream().map(SyncPlan::warned).forEach(conflicts::add);
        }
        conflicts.sort(Comparator.comparing(Change::path));
    }

    private static boolean risksSelection(Change change, SyncCategory category, String current) throws IOException {
        return SyncCategory.ofPath(change.path()) == category
                && current.equals(ActiveSchemeSettings.fileName(change.local(), category))
                && !current.equals(ActiveSchemeSettings.fileName(change.cloud(), category));
    }

    private static Change warned(Change change) {
        return new Change(change.path(), change.local(), change.cloud(), true);
    }

    static Map<String, String> advance(Map<String, String> baseline, Snapshot cloud,
                                       Set<SyncCategory> scope,
                                       boolean preserveMissingSelections) throws IOException {
        var next = new TreeMap<>(baseline);
        next.keySet().removeIf(path -> {
            SyncCategory selection = SyncCategory.selectionCategory(path);
            return selection == null
                    ? scope.contains(SyncCategory.ofPath(path))
                    : !preserveMissingSelections && scope.contains(selection);
        });
        for (var file : cloud.files.entrySet()) {
            next.put(file.getKey(), Snapshot.sha(file.getValue()));
        }
        for (var scheme : cloud.activeSchemes.entrySet()) {
            next.put(
                    scheme.getKey().selectionEntry(),
                    Snapshot.sha(scheme.getValue().getBytes(StandardCharsets.UTF_8))
            );
        }
        return Collections.unmodifiableMap(next);
    }

    static byte[] contents(Snapshot snapshot, String path) {
        SyncCategory selection = SyncCategory.selectionCategory(path);
        if (selection == null) {
            return snapshot.files.get(path);
        }
        String name = snapshot.activeSchemes.get(selection);
        return name == null ? null : name.getBytes(StandardCharsets.UTF_8);
    }

    private static String fingerprint(byte[] contents) throws IOException {
        return contents == null ? null : Snapshot.sha(contents);
    }
}
