package sync;

import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 仅更新 IntelliJ 263 中这两个组件的活动方案名称。 */
final class ActiveSchemeSettings {
    record State(Path file, String current, Set<String> available) {}

    static Set<String> fileNames(Map<String, byte[]> files, SyncCategory category) throws IOException {
        var names = new HashSet<String>();
        for (var file : files.entrySet()) {
            if (SyncCategory.ofPath(file.getKey()) != category) continue;
            String name = fileName(file.getValue(), category);
            if (name != null) names.add(name);
        }
        return names;
    }

    static String fileName(byte[] contents, SyncCategory category) throws IOException {
        if (contents == null) return null;
        Element root = Snapshot.xml(contents).getDocumentElement();
        String tag = category == SyncCategory.KEYMAPS ? "keymap" : "scheme";
        return root.getTagName().equals(tag) && root.hasAttribute("name") ? root.getAttribute("name") : null;
    }

    static byte[] patch(SyncCategory category, byte[] existing, String name) throws IOException {
        String componentName = category == SyncCategory.KEYMAPS ? "KeymapManager" : "EditorColorsManagerImpl";
        String elementName = category == SyncCategory.KEYMAPS ? "active_keymap" : "global_color_scheme";
        byte[] xml = existing == null ? "<application/>".getBytes(StandardCharsets.UTF_8) : existing;
        var document = Snapshot.xml(xml);
        Element root = document.getDocumentElement();
        if (!root.getTagName().equals("application")) throw new IOException("Unexpected scheme settings document");
        Element component = child(root, "component", componentName);
        if (component == null) {
            component = document.createElement("component");
            component.setAttribute("name", componentName);
            root.appendChild(component);
        }
        Element setting = child(component, elementName, null);
        if (setting == null) {
            setting = document.createElement(elementName);
            component.appendChild(setting);
        }
        setting.setAttribute("name", name);
        try (var out = new ByteArrayOutputStream()) {
            var transformer = TransformerFactory.newDefaultInstance().newTransformer();
            transformer.transform(new DOMSource(document), new StreamResult(out));
            if (out.size() > Snapshot.MAX_FILE) throw new IOException("Scheme settings exceed size limit");
            return out.toByteArray();
        } catch (javax.xml.transform.TransformerException e) {
            throw new IOException("Could not update active scheme settings", e);
        }
    }

    private static Element child(Element parent, String tag, String name) throws IOException {
        Element result = null;
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(tag) &&
                    (name == null || element.getAttribute("name").equals(name))) {
                if (result != null) throw new IOException("Duplicate scheme settings element");
                result = element;
            }
        }
        return result;
    }
}
