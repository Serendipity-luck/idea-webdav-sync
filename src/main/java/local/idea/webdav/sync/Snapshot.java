package local.idea.webdav.sync;

import org.w3c.dom.Document;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Validated in-memory snapshot of supported IDE settings.
 * Untrusted archives are fully verified in memory before any local write.
 */
public final class Snapshot {
    public static final List<String> ROOTS = Arrays.stream(SyncCategory.values())
            .filter(c -> c != SyncCategory.PLUGINS)
            .map(c -> c.root)
            .toList();

    public static final int MAX_FILE = 2 * 1024 * 1024;
    public static final int MAX_TOTAL = 20 * 1024 * 1024;
    public static final int MAX_ARCHIVE = 22 * 1024 * 1024;
    public static final int MAX_ENTRIES = 1000;

    static final String MANIFEST_ENTRY = "manifest.sha256";
    static final String FORMAT_V1 = "IDEA-WEBDAV-1";
    static final String FORMAT_V2 = "IDEA-WEBDAV-2";

    private static final int MAX_SEGMENT_UTF8_BYTES = 255;
    private static final int MAX_SCHEME_NAME_LENGTH = 512;
    private static final String FORBIDDEN_FILENAME_CHARS = "<>:\"/\\|?*";
    private static final Pattern WINDOWS_DEVICE = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?");

    public final SortedMap<String, byte[]> files;
    public final String plugins;
    public final Map<SyncCategory, String> activeSchemes;

    public Snapshot(Map<String, byte[]> files, String plugins) {
        this(files, plugins, Map.of());
    }

    public Snapshot(Map<String, byte[]> files, String plugins, Map<SyncCategory, String> activeSchemes) {
        SortedMap<String, byte[]> copy = new TreeMap<>();
        files.forEach((p, b) -> copy.put(p, b.clone()));
        this.files = Collections.unmodifiableSortedMap(copy);
        this.plugins = plugins;
        this.activeSchemes = Map.copyOf(activeSchemes);
    }

    public static boolean supportedFile(String p) {
        SyncCategory category = SyncCategory.ofPath(p);
        return category != null && category != SyncCategory.PLUGINS;
    }

    public static void path(String p) throws IOException {
        if (p == null) {
            throw new IOException("Unsupported settings path: null");
        }
        String[] parts = p.split("/", -1);
        if (parts.length < 2 || !ROOTS.contains(parts[0]) || !supportedFile(p) || p.contains("\\") || p.contains(":")) {
            throw new IOException("Unsupported settings path: " + asciiPath(p));
        }
        for (String part : parts) {
            if (!isValidSegment(part)) {
                throw new IOException("Invalid path segment: " + asciiPath(p));
            }
        }
    }

    private static boolean isValidSegment(String part) {
        if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")) {
            return false;
        }
        if (part.getBytes(StandardCharsets.UTF_8).length > MAX_SEGMENT_UTF8_BYTES) {
            return false;
        }
        if (WINDOWS_DEVICE.matcher(part).matches()) {
            return false;
        }
        for (int i = 0; i < part.length(); ) {
            int cp = part.codePointAt(i);
            if (Character.isISOControl(cp) || (cp < 128 && FORBIDDEN_FILENAME_CHARS.indexOf(cp) >= 0)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    static String asciiPath(String path) {
        if (path == null) {
            return "null";
        }
        var out = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c >= 32 && c <= 126) {
                out.append(c);
            } else {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            }
        }
        return out.toString();
    }

    static void rejectPathAliases(Set<String> previous, Set<String> next) throws IOException {
        var combined = new HashSet<>(previous);
        combined.addAll(next);
        var known = new HashMap<String, String>();
        for (String path : combined) {
            var prefix = new StringBuilder();
            for (String part : path.split("/")) {
                if (!prefix.isEmpty()) {
                    prefix.append('/');
                }
                prefix.append(part);
                String original = prefix.toString();
                String existing = known.putIfAbsent(original.toLowerCase(Locale.ROOT), original);
                if (existing != null && !existing.equals(original)) {
                    throw new IOException("Case-insensitive settings path collision: " + asciiPath(original));
                }
            }
        }
    }

    static String sha(byte[] b) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    static byte[] bounded(InputStream in, int max) throws IOException {
        byte[] b = in.readNBytes(max + 1);
        if (b.length > max) {
            throw new IOException("Data exceeds size limit");
        }
        return b;
    }

    static Document xml(byte[] b) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override
                public void error(SAXParseException e) throws SAXException {
                    throw e;
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            return builder.parse(new ByteArrayInputStream(b));
        } catch (Exception e) {
            throw new IOException("Settings must contain safe, valid XML", e);
        }
    }

    private static String text(byte[] bytes) throws IOException {
        try {
            String value = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            if (value.chars().anyMatch(c -> (c < 32 && c != 9 && c != 10 && c != 13) || c == 127)) {
                throw new IOException("Binary control character in text file");
            }
            return value;
        } catch (CharacterCodingException e) {
            throw new IOException("Invalid UTF-8 text", e);
        }
    }

    private static void validateSchemeName(String name) throws IOException {
        if (name == null || name.isBlank() || name.length() > MAX_SCHEME_NAME_LENGTH
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid active scheme name");
        }
    }

    private TreeMap<String, byte[]> buildEntries() throws IOException {
        var all = new TreeMap<String, byte[]>();
        for (var entry : files.entrySet()) {
            path(entry.getKey());
            all.put(entry.getKey(), entry.getValue());
        }
        for (var scheme : activeSchemes.entrySet()) {
            String entry = scheme.getKey().selectionEntry();
            if (entry == null) {
                throw new IOException("Unsupported active scheme category");
            }
            validateSchemeName(scheme.getValue());
            all.put(entry, scheme.getValue().getBytes(StandardCharsets.UTF_8));
        }
        if (plugins != null) {
            byte[] pluginBytes = plugins.getBytes(StandardCharsets.UTF_8);
            text(pluginBytes);
            all.put(SyncCategory.PLUGINS.root, pluginBytes);
        }
        return all;
    }

    private void validateContent(TreeMap<String, byte[]> entries, int extraBytes) throws IOException {
        if (entries.size() + 1 > MAX_ENTRIES) {
            throw new IOException("Too many settings files");
        }
        int total = extraBytes;
        for (var entry : entries.entrySet()) {
            byte[] data = entry.getValue();
            if (data.length > MAX_FILE) {
                throw new IOException("Data exceeds size limit");
            }
            total += data.length;
            if (total > MAX_TOTAL) {
                throw new IOException("Uncompressed data exceeds size limit");
            }
        }
        for (var entry : files.entrySet()) {
            if (SyncCategory.ofPath(entry.getKey()) == SyncCategory.FILE_TEMPLATES) {
                text(entry.getValue());
            } else {
                xml(entry.getValue());
            }
        }
    }

    Snapshot validate() throws IOException {
        var entries = buildEntries();
        int estimatedManifestBytes = (FORMAT_V2.length() + 1) + entries.keySet().stream()
                .mapToInt(key -> 65 + key.getBytes(StandardCharsets.UTF_8).length + 1)
                .sum();
        validateContent(entries, estimatedManifestBytes);
        return this;
    }

    public Snapshot filtered(Set<SyncCategory> scope) {
        SyncCategory.requireSelection(scope);
        Map<String, byte[]> selected = new TreeMap<>();
        files.forEach((p, b) -> {
            if (scope.contains(SyncCategory.ofPath(p))) {
                selected.put(p, b);
            }
        });
        var schemes = new EnumMap<SyncCategory, String>(SyncCategory.class);
        activeSchemes.forEach((category, name) -> {
            if (scope.contains(category)) {
                schemes.put(category, name);
            }
        });
        return new Snapshot(selected, scope.contains(SyncCategory.PLUGINS) ? plugins : null, schemes);
    }

    /**
     * Replace selected categories, including deletions, preserving everything else remotely.
     */
    public Snapshot replacing(Snapshot local, Set<SyncCategory> scope) {
        SyncCategory.requireSelection(scope);
        Map<String, byte[]> merged = new TreeMap<>();
        files.forEach((p, b) -> {
            if (!scope.contains(SyncCategory.ofPath(p))) {
                merged.put(p, b);
            }
        });
        Snapshot selected = local.filtered(scope);
        merged.putAll(selected.files);
        var schemes = new EnumMap<SyncCategory, String>(SyncCategory.class);
        activeSchemes.forEach((category, name) -> {
            if (!scope.contains(category)) {
                schemes.put(category, name);
            }
        });
        schemes.putAll(selected.activeSchemes);
        return new Snapshot(merged, scope.contains(SyncCategory.PLUGINS) ? local.plugins : plugins, schemes);
    }

    public byte[] encode() throws IOException {
        var all = buildEntries();
        StringBuilder manifest = new StringBuilder(activeSchemes.isEmpty() ? FORMAT_V1 + "\n" : FORMAT_V2 + "\n");
        for (var e : all.entrySet()) {
            manifest.append(sha(e.getValue())).append(' ').append(e.getKey()).append('\n');
        }
        byte[] manifestBytes = manifest.toString().getBytes(StandardCharsets.UTF_8);
        if (manifestBytes.length > MAX_FILE) {
            throw new IOException("Data exceeds size limit");
        }
        validateContent(all, manifestBytes.length);
        all.put(MANIFEST_ENTRY, manifestBytes);

        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            for (var e : all.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        byte[] bytes = out.toByteArray();
        if (bytes.length > MAX_ARCHIVE) {
            throw new IOException("Archive too large");
        }
        return bytes;
    }

    public static Snapshot decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_ARCHIVE) {
            throw new IOException("Archive too large");
        }
        Map<String, byte[]> all = new TreeMap<>();
        int total = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String p = entry.getName();
                if (!p.equals(MANIFEST_ENTRY) && !p.equals(SyncCategory.PLUGINS.root)
                        && SyncCategory.selectionCategory(p) == null) {
                    path(p);
                }
                if (entry.isDirectory() || all.containsKey(p) || all.size() >= MAX_ENTRIES) {
                    throw new IOException("Duplicate entry, directory or too many entries");
                }
                byte[] b = bounded(zip, MAX_FILE);
                total += b.length;
                if (total > MAX_TOTAL) {
                    throw new IOException("Uncompressed data exceeds size limit");
                }
                all.put(p, b);
            }
        }
        byte[] manifest = all.remove(MANIFEST_ENTRY);
        if (manifest == null) {
            throw new IOException("Missing manifest");
        }
        String manifestText = text(manifest);
        if (manifestText.endsWith("\n")) {
            manifestText = manifestText.substring(0, manifestText.length() - 1);
        }
        String[] lines = manifestText.split("\n", -1);
        boolean hasSchemeMetadata = lines.length > 0 && lines[0].equals(FORMAT_V2);
        if (lines.length == 0 || (!hasSchemeMetadata && !lines[0].equals(FORMAT_V1)) || lines.length != all.size() + 1) {
            throw new IOException("Invalid manifest");
        }
        Set<String> seen = new HashSet<>();
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].length() < 66 || lines[i].charAt(64) != ' ') {
                throw new IOException("Invalid manifest");
            }
            String p = lines[i].substring(65);
            byte[] b = all.get(p);
            if (!seen.add(p) || b == null || !sha(b).equals(lines[i].substring(0, 64))) {
                throw new IOException("SHA256 verification failed");
            }
        }
        byte[] pluginBytes = all.remove(SyncCategory.PLUGINS.root);
        String plugins = pluginBytes == null ? null : text(pluginBytes);
        var schemes = new EnumMap<SyncCategory, String>(SyncCategory.class);
        for (SyncCategory category : List.of(SyncCategory.KEYMAPS, SyncCategory.COLORS)) {
            byte[] selection = all.remove(category.selectionEntry());
            if (selection == null) {
                continue;
            }
            String name = text(selection);
            if (!hasSchemeMetadata) {
                throw new IOException("Invalid active scheme name");
            }
            validateSchemeName(name);
            schemes.put(category, name);
        }
        for (var entry : all.entrySet()) {
            if (SyncCategory.ofPath(entry.getKey()) == SyncCategory.FILE_TEMPLATES) {
                text(entry.getValue());
            } else {
                xml(entry.getValue());
            }
        }
        return new Snapshot(all, plugins, schemes);
    }
}
