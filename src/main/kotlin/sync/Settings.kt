package sync

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.*
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.*

@Service(Service.Level.APP)
@State(name = "PersonalWebDavSyncSettings", storages = [Storage("personal-webdav-sync.xml", roamingType = RoamingType.DISABLED)])
class Settings : SimplePersistentStateComponent<Settings.State>(State()) {
    class State : BaseState() {
        var url by string("")
        var username by string("")
        var language by string("zh")
        var categories by string(SyncCategory.serialize(java.util.EnumSet.allOf(SyncCategory::class.java)))
    }
    private fun attrs() = CredentialAttributes(generateServiceName("PersonalWebDavSync", "webdav"))
    var password: String
        get() = PasswordSafe.instance.getPassword(attrs()).orEmpty()
        set(v) { PasswordSafe.instance.set(attrs(), Credentials(state.username.orEmpty(), v)) }
    companion object {
        fun instance(): Settings = ApplicationManager.getApplication().getService(Settings::class.java)
        fun exportPluginList(): String = PluginManagerCore.plugins
            .filter { !it.isBundled }
            .sortedBy { it.pluginId.idString }
            .joinToString("\n") { "${it.pluginId.idString}\t${it.name}\t${it.version}\t${if (PluginManagerCore.isDisabled(it.pluginId)) "disabled" else "enabled"}" }
            .let { if (it.isEmpty()) "(none)\n" else "$it\n" }
    }
}

class SyncConfigurable : Configurable {
    private data class Connection(val url: String, val username: String, val password: String)
    private data class Preview(val connection: Connection, val scope: Set<SyncCategory>, val upload: UploadPreview)
    private data class Outcome(val render: () -> String, val preview: Preview? = null)
    private val urlField = JTextField()
    private val userField = JTextField()
    private val passField = JPasswordField()
    private val language = JComboBox(arrayOf("简体中文", "English"))
    private val outArea = JTextArea(16, 72).apply { isEditable = false }
    private val client = WebDavClient()
    private val buttons = mutableListOf<JButton>()
    private val checks = linkedMapOf<SyncCategory, JCheckBox>()
    private val refreshers = mutableListOf<() -> Unit>()
    private var lastPreview: Preview? = null
    private var feedback: () -> String = { "" }
    private var activeTask: Task.Backgroundable? = null
    private var activeTaskTitle: (() -> String)? = null
    private var busy = false
    private var disposed = false
    private var loading = false
    private var revision = 0
    private val chinese get() = language.selectedIndex == 0
    private fun tr(zh: String, en: String) = if (chinese) zh else en
    private fun show(render: () -> String) {
        feedback = render
        outArea.text = render()
        outArea.caretPosition = 0
    }
    private fun scope(): Set<SyncCategory> = checks.filterValues { it.isSelected }.keys.toSet()
    private fun requireScope(): Set<SyncCategory>? {
        val selected = scope()
        if (selected.isEmpty()) { show { tr("请至少勾选一项同步内容。", "Select at least one category.") }; return null }
        return selected
    }
    init {
        val listener = object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = connectionOrScopeChanged()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = connectionOrScopeChanged()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = connectionOrScopeChanged()
        }
        listOf(urlField, userField, passField).forEach { it.document.addDocumentListener(listener) }
        language.addActionListener {
            if (!loading) {
                Settings.instance().state.language = if (chinese) "zh" else "en"
                refreshers.forEach { it() }
                activeTask?.title = activeTaskTitle?.invoke().orEmpty()
                show(feedback)
            }
        }
    }
    private fun invalidatePreview() {
        lastPreview = null
        revision++
    }
    private fun connectionOrScopeChanged() {
        invalidatePreview()
        if (!loading) show { tr("连接或同步内容已改变。上传前请重新预览。", "Connection or categories changed. Preview again before uploading.") }
    }
    private fun connection() = Connection(urlField.text.trim(), userField.text.trim(), String(passField.password))
    override fun getDisplayName() = tr("个人设置 WebDAV 同步", "Personal Settings WebDAV Sync")
    override fun createComponent(): JComponent {
        disposed = false
        refreshers.clear(); buttons.clear(); checks.clear()
        fun label(zh: String, en: String) = JLabel().also { l -> refreshers.add { l.text = tr(zh, en) } }
        val form = JPanel(GridLayout(4, 2, 6, 6)).apply {
            add(label("语言", "Language")); add(language)
            add(label("WebDAV 地址", "WebDAV URL")); add(urlField)
            add(label("账号", "Username")); add(userField)
            add(label("密码", "Password")); add(passField)
        }
        val categories = JPanel(GridLayout(0, 3, 6, 6))
        SyncCategory.values().forEach { category ->
            val check = JCheckBox()
            checks[category] = check
            refreshers.add {
                check.text = category.label(chinese)
                check.toolTipText = tr("勾选后将包含在上传、下载或备份中。", "Include this category in uploads, downloads, and backups.")
            }
            check.addActionListener {
                if (!loading) {
                    Settings.instance().state.categories = SyncCategory.serialize(scope())
                    connectionOrScopeChanged()
                }
            }
            categories.add(check)
        }
        val btns = JPanel(FlowLayout(FlowLayout.LEFT))
        fun button(zh: String, en: String, zhTip: String, enTip: String, action: () -> Unit) {
            val b = JButton().apply { addActionListener { if (!busy) action() } }
            refreshers.add { b.text = tr(zh, en); b.toolTipText = tr(zhTip, enTip) }
            buttons.add(b); btns.add(b)
        }
        button("测试连接", "Test connection", "检查地址和账号密码是否可用", "Check the URL and credentials") {
            val c = connection()
            runBg("测试连接", "Testing connection") {
                client.test(c.url, c.username, c.password)
                Outcome({ tr("连接成功。", "Connection successful.") })
            }
        }
        button("预览上传变更", "Preview upload changes", "查看上传会对云端新增、修改或删除的文件", "See which cloud files the upload will add, modify, or delete") { fetchAndPreview() }
        button("上传本机设置", "Upload local settings", "提交预览中的内容，保留云端其他类别", "Upload the previewed settings and preserve other cloud categories") { uploadLocal() }
        button("下载恢复包", "Download restore ZIP", "下载云端最新备份，仅保存已勾选内容", "Download the latest cloud backup and save only selected categories") { exportRemote() }
        button("备份本机设置", "Back up local settings", "将已勾选内容保存为 ZIP", "Save selected local categories as a ZIP") { exportLocal() }
        val hint = label("勾选要同步的内容。插件清单仅供查看，不会安装插件。恢复需退出 IDE 后手动解压。", "Choose what to sync. The plugin list is for reference only. Exit the IDE before restoring files manually.")
        val top = JPanel(BorderLayout(6, 6)).apply {
            add(form, BorderLayout.NORTH); add(categories, BorderLayout.CENTER); add(hint, BorderLayout.SOUTH)
        }
        reset()
        return JPanel(BorderLayout(8, 8)).apply {
            add(top, BorderLayout.NORTH); add(JScrollPane(outArea), BorderLayout.CENTER); add(btns, BorderLayout.SOUTH)
        }
    }
    override fun isModified(): Boolean {
        val c = connection()
        val s = Settings.instance()
        return c.url != s.state.url.orEmpty() || c.username != s.state.username.orEmpty() || c.password != s.password
    }
    override fun apply() {
        val c = connection()
        val s = Settings.instance()
        s.state.url = c.url; s.state.username = c.username; s.password = c.password
    }
    override fun reset() {
        val s = Settings.instance()
        loading = true
        try {
            language.selectedIndex = if (s.state.language == "en") 1 else 0
            val selected = SyncCategory.parse(s.state.categories.orEmpty())
            checks.forEach { (category, check) -> check.isSelected = selected.contains(category) }
            urlField.text = s.state.url.orEmpty(); userField.text = s.state.username.orEmpty(); passField.text = s.password
            invalidatePreview()
            refreshers.forEach { it() }
            show { tr("勾选同步内容后，可以预览上传变更或下载恢复包。", "Choose categories, then preview upload changes or download a restore ZIP.") }
        } finally { loading = false }
    }
    override fun disposeUIResources() {
        disposed = true
        invalidatePreview()
        show { "" }
    }
    private fun previewFor(c: Connection, selected: Set<SyncCategory>) = lastPreview?.takeIf {
        it.connection == c && it.scope == selected
    }
    private fun plugins(selected: Set<SyncCategory>) = if (selected.contains(SyncCategory.PLUGINS)) Settings.exportPluginList() else ""
    private fun renderPreview(preview: Preview) = buildString {
        val upload = preview.upload
        if (!upload.remoteExists()) {
            appendLine(tr("云端还没有备份。本次上传会创建备份。", "No cloud backup exists yet. Uploading will create one."))
        } else if (upload.added().isEmpty() && upload.modified().isEmpty() && upload.deleted().isEmpty()) {
            appendLine(tr("所选类别与云端一致。", "The selected categories already match the cloud."))
        } else {
            appendLine(tr("确认上传后，云端将发生以下变更。", "Confirming the upload will make these changes in the cloud."))
        }
        appendLine(tr("新增 ${upload.added().size} 项，修改 ${upload.modified().size} 项，删除 ${upload.deleted().size} 项。",
            "${upload.added().size} added, ${upload.modified().size} modified, ${upload.deleted().size} deleted."))
        if (upload.clearedCategories().isNotEmpty()) {
            val categories = upload.clearedCategories().joinToString(tr("、", ", ")) { it.label(chinese) }
            appendLine(tr("以下已勾选类别在本机为空，上传会清空云端对应类别：$categories",
                "These selected categories are empty locally. Uploading will clear them in the cloud: $categories"))
        }
        fun appendChanges(label: String, paths: List<String>) {
            if (paths.isEmpty()) return
            appendLine()
            appendLine(label)
            paths.forEach { appendLine("  $it") }
        }
        appendChanges(tr("新增", "Added"), upload.added())
        appendChanges(tr("修改", "Modified"), upload.modified())
        appendChanges(tr("删除", "Deleted"), upload.deleted())
        if (SyncCategory.PLUGINS in preview.scope) {
            appendLine()
            appendLine(tr("云端插件清单（仅供查看）", "Cloud plugin list (for reference only)"))
            append(upload.remotePlugins() ?: tr("无", "None"))
        }
    }
    private fun fetchAndPreview() {
        val selected = requireScope() ?: return
        val c = connection()
        val configDir = PathManager.getConfigDir()
        invalidatePreview()
        runBg("正在准备上传预览", "Preparing upload preview") {
            val remote = client.download(c.url, c.username, c.password)
            val preview = Preview(c, selected, ConfigStore(configDir).previewUpload(remote, plugins(selected), selected))
            Outcome({ renderPreview(preview) }, preview)
        }
    }
    private fun exportTarget(configDir: Path): Path? {
        val chooser = JFileChooser().apply {
            locale = if (chinese) java.util.Locale.SIMPLIFIED_CHINESE else java.util.Locale.ENGLISH
            updateUI()
            dialogTitle = tr("保存设置包", "Save settings ZIP")
            approveButtonText = tr("保存", "Save")
            selectedFile = java.io.File("idea-settings-pending-restore.zip")
        }
        if (chooser.showDialog(outArea, tr("保存", "Save")) != JFileChooser.APPROVE_OPTION) return null
        val path = chooser.selectedFile.toPath().toAbsolutePath().normalize()
        if (path.startsWith(configDir)) {
            show { tr("请选择 IDE 配置目录以外的位置。", "Choose a location outside the IDE configuration directory.") }; return null
        }
        if (Files.exists(path)) { show { tr("文件已存在，请选择新文件名。", "The file already exists. Choose a new filename.") }; return null }
        return path
    }
    private fun exportRemote() {
        val selected = requireScope() ?: return
        val c = connection()
        val configDir = PathManager.getConfigDir().toAbsolutePath().normalize()
        val target = exportTarget(configDir) ?: return
        runBg("正在下载恢复包", "Downloading restore ZIP") {
            val archive = client.downloadForRestore(c.url, c.username, c.password, selected)
                ?: return@runBg Outcome({ tr("云端还没有可下载的备份。", "There is no cloud backup to download.") })
            ConfigStore(configDir).saveArchive(target, archive)
            Outcome({ tr("恢复包已保存到：$target\nIDE 配置目录：$configDir\n请完全退出 IDE，备份配置目录，再解压恢复包并手动复制所需文件。",
                "Restore ZIP saved to: $target\nIDE configuration directory: $configDir\nExit the IDE completely and back up the configuration directory. Then extract the ZIP and copy the files you need.") })
        }
    }
    private fun needPreview() = show { tr("上传前请先点击「预览上传变更」。", "Click Preview upload changes before uploading.") }
    private fun uploadLocal() {
        val selected = requireScope() ?: return
        val c = connection()
        val p = previewFor(c, selected)
        if (p == null) { needPreview(); return }
        invalidatePreview()
        runBg("正在上传本机设置", "Uploading local settings") {
            val etag = p.upload.upload(client, c.url, c.username, c.password)
            Outcome({ tr("上传成功（版本 $etag）。云端未勾选内容已保留。下次上传前请重新预览。", "Upload successful (version $etag). Unselected cloud content was preserved. Preview again before the next upload.") })
        }
    }
    private fun exportLocal() {
        val selected = requireScope() ?: return
        val configDir = PathManager.getConfigDir().toAbsolutePath().normalize()
        val target = exportTarget(configDir) ?: return
        val pluginList = plugins(selected)
        runBg("正在备份本机设置", "Backing up local settings") {
            val store = ConfigStore(configDir)
            store.saveArchive(target, store.exportSnapshot(pluginList, selected).encode())
            Outcome({ tr("已将勾选内容备份到：$target", "Selected categories backed up to: $target") })
        }
    }
    private fun setBusy(value: Boolean) {
        busy = value
        buttons.forEach { it.isEnabled = !value }
        checks.values.forEach { it.isEnabled = !value }
        listOf(urlField, userField, passField).forEach { it.isEnabled = !value }
    }
    private fun failure(e: Exception): Outcome {
        // Exception messages from the platform may use the OS language. Show only our English core diagnostics.
        val detail = e.message.orEmpty().takeIf { text -> text.all { it.code in 32..126 } } ?: e.javaClass.simpleName
        return Outcome({ tr("操作失败：$detail\n请检查连接和设置包。若已发出上传，请重新预览确认云端结果。", "Operation failed: $detail\nCheck the connection and snapshot. If an upload was sent, preview again to confirm the cloud state.") })
    }
    private fun runBg(zh: String, en: String, work: () -> Outcome) {
        check(SwingUtilities.isEventDispatchThread())
        if (busy || disposed) return
        val startedRevision = revision
        setBusy(true)
        show { tr(zh, en) }
        try {
            activeTaskTitle = { tr(zh, en) }
            val task = object : Task.Backgroundable(null, tr(zh, en), false) {
                override fun run(indicator: ProgressIndicator) {
                    val result = try { work() } catch (e: Exception) {
                        if (e is InterruptedException) Thread.currentThread().interrupt()
                        failure(e)
                    }
                    SwingUtilities.invokeLater {
                        activeTask = null; activeTaskTitle = null
                        setBusy(false)
                        if (!disposed && startedRevision == revision) {
                            result.preview?.let { lastPreview = it }
                            show(result.render)
                        }
                    }
                }
            }
            activeTask = task
            ProgressManager.getInstance().run(task)
        } catch (e: Exception) {
            activeTask = null; activeTaskTitle = null
            setBusy(false); show(failure(e).render)
        }
    }
}
