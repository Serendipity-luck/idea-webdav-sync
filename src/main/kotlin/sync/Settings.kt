package sync

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.SaveAndSyncHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ex.ApplicationEx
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
    private data class Outcome(val render: () -> String, val preview: Preview? = null, val after: (() -> Unit)? = null)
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
                check.toolTipText = tr("勾选后将包含在同步、下载或备份中。", "Include this category when syncing, downloading, or backing up.")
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
        button("从云端同步并应用", "Sync and apply from cloud", "将已勾选的设置应用到本机，有冲突时逐项选择", "Apply selected cloud settings locally and resolve conflicts") { syncFromCloud() }
        button("下载恢复包", "Download restore ZIP", "下载云端最新备份，仅保存已勾选内容", "Download the latest cloud backup and save only selected categories") { exportRemote() }
        button("备份本机设置", "Back up local settings", "将已勾选内容保存为 ZIP", "Save selected local categories as a ZIP") { exportLocal() }
        val hint = label("勾选要同步的内容。应用变更需要重启 IDE。插件清单仅供查看。", "Choose what to sync. Applying changes requires an IDE restart. The plugin list is for reference only.")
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
            val result = runCatching { SyncStore(PathManager.getConfigDir()).lastResult() }
            show {
                when {
                    SyncApplication.instance().hasPending() -> pendingMessage()
                    result.isFailure -> tr("无法读取上次同步结果。", "Could not read the last synchronization result.")
                    result.getOrNull() != null -> renderApplyResult(result.getOrThrow()!!)
                    else -> tr("勾选同步内容后，可以预览上传或从云端同步。", "Choose categories, then preview an upload or sync from the cloud.")
                }
            }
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
            paths.forEach { appendLine("  ${syncPathLabel(it, chinese)}") }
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
        val activeSchemes = IdeSchemeState.names(selected)
        invalidatePreview()
        runBg("正在准备上传预览", "Preparing upload preview") {
            val remote = client.download(c.url, c.username, c.password)
            val local = ConfigStore(configDir).exportSnapshot(plugins(selected), selected, activeSchemes)
            val preview = Preview(c, selected, UploadPreview(remote, local, selected))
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
            SyncApplication.instance().withAvailableStore { store ->
                val context = SyncStore.Context.of(c.url, c.username)
                val etag = p.upload.upload(client, c.url, c.username, c.password)
                val recorded = runCatching { store.recordUpload(context, p.upload.uploadedSelection(), selected) }.isSuccess
                Outcome({
                    if (recorded) tr("上传成功（版本 $etag）。云端未勾选内容已保留。下次上传前请重新预览。",
                        "Upload successful (version $etag). Unselected cloud content was preserved. Preview again before the next upload.")
                    else tr("上传成功（版本 $etag），但未能保存本机同步基线。", "Upload successful (version $etag), but the local sync baseline could not be saved.")
                })
            }
        }
    }
    private fun exportLocal() {
        val selected = requireScope() ?: return
        val configDir = PathManager.getConfigDir().toAbsolutePath().normalize()
        val target = exportTarget(configDir) ?: return
        val pluginList = plugins(selected)
        val activeSchemes = IdeSchemeState.names(selected)
        runBg("正在备份本机设置", "Backing up local settings") {
            val store = ConfigStore(configDir)
            store.saveArchive(target, store.exportSnapshot(pluginList, selected, activeSchemes).encode())
            Outcome({ tr("已将勾选内容备份到：$target", "Selected categories backed up to: $target") })
        }
    }
    private fun syncFromCloud() {
        val operations = SyncApplication.instance()
        if (operations.hasPending()) {
            reviewPending(operations)
            return
        }
        val selected = requireScope() ?: return
        val c = connection()
        val app = ApplicationManager.getApplication()
        val schemes = try {
            if (!SaveAndSyncHandler.getInstance().saveSettingsUnderModalProgress(app)) {
                show { tr("IDE 未能保存当前设置。请保存后重试。", "The IDE could not save the current settings. Save them and try again.") }
                return
            }
            IdeSchemeState.capture(selected)
        } catch (error: Exception) {
            show(failure(error).render)
            return
        }
        runBg("正在比较本机和云端设置", "Comparing local and cloud settings") {
            operations.withAvailableStore { store ->
                val context = SyncStore.Context.of(c.url, c.username)
                val remote = client.downloadReadOnly(c.url, c.username, c.password, selected)
                    ?: return@withAvailableStore Outcome({ tr("云端还没有可应用的设置包。", "There is no cloud snapshot to apply.") })
                val local = ConfigStore(PathManager.getConfigDir()).exportSnapshot(null, selected, schemes.mapValues { it.value.current() })
                val plan = SyncPlan(local, remote, selected, store.baseline(context), schemes.mapValues { it.value.available() })
                Outcome({ tr("已完成设置比较。", "Compared the settings.") }, after = { reviewSync(operations, context, plan) })
            }
        }
    }

    private fun reviewSync(operations: SyncApplication, context: SyncStore.Context, plan: SyncPlan) {
        val conflicts = plan.conflicts()
        val choices = if (conflicts.isEmpty()) emptyMap() else {
            val dialog = SyncConflictsDialog(outArea, conflicts, chinese)
            if (!dialog.showAndGet()) {
                show { tr("已取消同步。", "Synchronization canceled.") }
                return
            }
            dialog.choices()
        }
        val resolved = plan.resolve(choices)
        if (resolved.changes().isEmpty()) {
            runBg("正在记录同步结果", "Recording synchronization result") {
                operations.withAvailableStore { it.recordUnchanged(context, resolved) }
                Outcome({ withPluginList(tr("已同步。本机设置无需修改。", "Synchronized. No local settings needed to change."), plan.cloudPlugins()) })
            }
            return
        }
        val added = resolved.changes().count { it.local() == null }
        val deleted = resolved.changes().count { it.cloud() == null }
        val modified = resolved.changes().size - added - deleted
        val summary = buildString {
            append(tr("即将应用云端设置。新增 $added 项，修改 $modified 项，删除 $deleted 项。退出 IDE 时会先备份本机设置。",
                "Apply cloud settings with $added added, $modified modified, and $deleted deleted. The IDE backs up local settings before it applies the changes on exit."))
            if (resolved.changes().any { it.risksActiveSelection() }) {
                append("\n" + tr("当前方案将不可用时，IDE 会改用可用方案。", "IDEA will use an available scheme if the current one is removed."))
            }
        }
        val canRestart = ApplicationManager.getApplication().isRestartCapable
        val restart = tr("立即重启", "Restart now")
        val later = tr("稍后重启", "Restart later")
        val cancel = tr("取消", "Cancel")
        val options = if (canRestart) arrayOf(restart, later, cancel) else arrayOf(later, cancel)
        val choice = JOptionPane.showOptionDialog(outArea, summary, tr("应用云端设置", "Apply cloud settings"),
            JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, later)
        if (choice < 0 || options[choice] == cancel) {
            show { tr("已取消同步。", "Synchronization canceled.") }
            return
        }
        val restartNow = options[choice] == restart
        runBg("正在准备应用设置", "Preparing to apply settings") {
            operations.queue(context, resolved)
            Outcome({ withPluginList(pendingMessage(), plan.cloudPlugins()) }, after = { if (restartNow) restartIde() })
        }
    }

    private fun pendingMessage() = tr("设置等待应用。请正常退出并重新打开 IDE。再次点击同步可取消本次应用。",
        "Settings are queued. Exit normally and reopen the IDE. Click Sync and apply again to cancel the queued application.")

    private fun reviewPending(operations: SyncApplication) {
        val restart = tr("立即重启", "Restart now")
        val cancel = tr("取消本次应用", "Cancel queued application")
        val keep = tr("继续等待", "Keep queued")
        val options = if (ApplicationManager.getApplication().isRestartCapable) arrayOf(restart, cancel, keep) else arrayOf(cancel, keep)
        val choice = JOptionPane.showOptionDialog(outArea, pendingMessage(), tr("等待应用设置", "Settings queued"),
            JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, keep)
        if (choice < 0) return
        when (options[choice]) {
            cancel -> {
                operations.cancel()
                show { tr("已取消等待应用的设置。", "Canceled the queued settings application.") }
            }
            restart -> restartIde()
        }
    }

    private fun restartIde() {
        (ApplicationManager.getApplication() as ApplicationEx).restart(true)
    }

    private fun withPluginList(message: String, list: String?) = if (list == null) message else
        "$message\n\n${tr("云端插件清单（仅供查看）", "Cloud plugin list (for reference only)")}\n$list"

    private fun renderApplyResult(result: SyncStore.Result) = buildString {
        when (result.status()) {
            "success" -> appendLine(tr("云端设置已应用。", "Cloud settings were applied."))
            "interrupted" -> appendLine(tr("上次应用设置时中断。请检查本机设置和备份后再同步。",
                "The last settings application was interrupted. Check local settings and the backup before synchronizing again."))
            else -> appendLine(tr("上次应用失败。请再次点击同步重试。", "The last application failed. Run synchronization again to retry."))
        }
        if (result.detail().isNotEmpty()) appendLine(result.detail())
        if (result.skipped().isNotEmpty()) {
            val categories = result.skipped().joinToString(tr("、", ", ")) { it.label(chinese) }
            appendLine(tr("云端指定的方案在本机不可用，未更新活动方案：$categories",
                "The requested schemes were unavailable locally. The active scheme setting was skipped for $categories."))
        }
        if (result.backup().isNotEmpty()) {
            val backup = PathManager.getConfigDir().resolve(result.backup())
            append(tr("应用前备份：$backup", "Backup before applying: $backup"))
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
                            result.after?.invoke()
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
