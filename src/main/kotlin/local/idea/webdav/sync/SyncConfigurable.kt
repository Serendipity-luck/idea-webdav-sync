package local.idea.webdav.sync

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ex.ApplicationEx
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class SyncConfigurable : Configurable {
    private data class Connection(val url: String, val username: String, val password: String)
    private data class Preview(val connection: Connection, val scope: Set<SyncCategory>, val upload: UploadPreview)
    private data class Outcome(val render: () -> String, val preview: Preview? = null, val after: (() -> Unit)? = null)

    private val urlField = JBTextField()
    private val userField = JBTextField()
    private val passField = JBPasswordField()
    private val language = ComboBox(arrayOf("简体中文", "English"))
    private val outArea = JTextArea(16, 72).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
    }

    private val buttons = mutableListOf<JButton>()
    private val checks = linkedMapOf<SyncCategory, JBCheckBox>()
    private val refreshers = mutableListOf<() -> Unit>()
    private var dismissButton: JButton? = null

    private var lastPreview: Preview? = null
    private var feedback: () -> String = { "" }
    private var activeTask: Task.Backgroundable? = null
    private var activeTaskTitle: (() -> String)? = null
    private var savedPassword: String? = null
    private var passwordEdited = false
    private var busy = false
    private var disposed = false
    private var loading = false
    private var revision = 0
    private var loadGeneration = 0

    private val chinese: Boolean get() = language.selectedIndex == 0
    private val client: WebDavClient get() = SyncApplication.instance().client

    init {
        loading = true
        try {
            language.selectedIndex = if (Settings.instance().state.language == "en") 1 else 0
        } finally {
            loading = false
        }

        val fieldListener = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = connectionOrScopeChanged()
            override fun removeUpdate(e: DocumentEvent) = connectionOrScopeChanged()
            override fun changedUpdate(e: DocumentEvent) = connectionOrScopeChanged()
        }
        urlField.document.addDocumentListener(fieldListener)
        userField.document.addDocumentListener(fieldListener)

        val passListener = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = onPasswordInput()
            override fun removeUpdate(e: DocumentEvent) = onPasswordInput()
            override fun changedUpdate(e: DocumentEvent) = onPasswordInput()
        }
        passField.document.addDocumentListener(passListener)

        language.addActionListener {
            if (!loading) {
                Settings.instance().state.language = if (chinese) "zh" else "en"
                refreshers.forEach { it() }
                activeTask?.title = activeTaskTitle?.invoke().orEmpty()
                show(feedback)
            }
        }
    }

    private fun tr(zh: String, en: String): String = if (chinese) zh else en

    private fun show(render: () -> String) {
        feedback = render
        outArea.text = render()
        outArea.caretPosition = 0
    }

    private fun scope(): Set<SyncCategory> = checks.filterValues { it.isSelected }.keys.toSet()

    private fun requireScope(): Set<SyncCategory>? {
        val selected = scope()
        if (selected.isEmpty()) {
            show { tr("请至少勾选一项同步内容。", "Select at least one category.") }
            return null
        }
        return selected
    }

    private fun invalidatePreview() {
        lastPreview = null
        revision++
    }

    private fun onPasswordInput() {
        if (!loading) {
            passwordEdited = true
        }
        connectionOrScopeChanged()
    }

    private fun connectionOrScopeChanged() {
        if (loading) return
        val hadPreview = lastPreview != null
        invalidatePreview()
        if (hadPreview) {
            show {
                tr(
                    "连接或同步内容已改变。上传前请重新预览。",
                    "Connection or categories changed. Preview again before uploading."
                )
            }
        }
    }

    private fun connection(): Connection =
        Connection(urlField.text.trim(), userField.text.trim(), String(passField.password))

    private fun resolveConnectionForBackground(snapshot: Connection, loadSavedPassword: Boolean): Connection =
        if (loadSavedPassword) snapshot.copy(password = Settings.instance().loadPassword()) else snapshot

    override fun getDisplayName(): String = tr("个人设置 WebDAV 同步", "Personal Settings WebDAV Sync")

    override fun createComponent(): JComponent {
        disposed = false
        refreshers.clear()
        buttons.clear()
        checks.clear()
        dismissButton = null

        fun label(zh: String, en: String): JBLabel =
            JBLabel().also { l -> refreshers.add { l.text = tr(zh, en) } }

        val form = JPanel(GridLayout(4, 2, 6, 6)).apply {
            add(label("语言", "Language"))
            add(language)
            add(label("WebDAV 地址", "WebDAV URL"))
            add(urlField)
            add(label("账号", "Username"))
            add(userField)
            add(label("密码", "Password"))
            add(passField)
        }

        val categories = JPanel(GridLayout(0, 3, 6, 6))
        SyncCategory.entries.forEach { category ->
            val check = JBCheckBox()
            checks[category] = check
            refreshers.add {
                check.text = category.label(chinese)
                check.toolTipText = tr(
                    "勾选后将包含在同步、下载或备份中。",
                    "Include this category when syncing, downloading, or backing up."
                )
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
        fun button(zh: String, en: String, zhTip: String, enTip: String, action: () -> Unit): JButton {
            val button = JButton().apply {
                addActionListener { if (!busy) action() }
            }
            refreshers.add {
                button.text = tr(zh, en)
                button.toolTipText = tr(zhTip, enTip)
            }
            buttons.add(button)
            btns.add(button)
            return button
        }

        button("测试连接", "Test connection", "检查地址和账号密码是否可用", "Check the URL and credentials") {
            testConnection()
        }
        button(
            "预览上传变更",
            "Preview upload changes",
            "查看上传会对云端新增、修改或删除的文件",
            "See which cloud files the upload will add, modify, or delete"
        ) { fetchAndPreview() }
        button(
            "上传本机设置",
            "Upload local settings",
            "提交预览中的内容，保留云端其他类别",
            "Upload the previewed settings and preserve other cloud categories"
        ) { uploadLocal() }
        button(
            "从云端同步并应用",
            "Sync and apply from cloud",
            "将已勾选的设置应用到本机，有冲突时逐项选择",
            "Apply selected cloud settings locally and resolve conflicts"
        ) { syncFromCloud() }
        button(
            "下载恢复包",
            "Download restore ZIP",
            "下载云端最新备份，仅保存已勾选内容",
            "Download the latest cloud backup and save only selected categories"
        ) { exportRemote() }
        button(
            "备份本机设置",
            "Back up local settings",
            "将已勾选内容保存为 ZIP",
            "Save selected local categories as a ZIP"
        ) { exportLocal() }
        dismissButton = button(
            "忽略中断提示",
            "Dismiss warning",
            "确认已检查本机设置与备份后，清除旧的中断提示",
            "Clear stale interruption warnings after inspecting local settings and backups"
        ) { dismissInterruptions() }.apply {
            isVisible = false
        }

        val hint = label(
            "勾选要同步的内容。应用变更需要重启 IDE。插件清单仅供查看。",
            "Choose what to sync. Applying changes requires an IDE restart. The plugin list is for reference only."
        )
        val top = JPanel(BorderLayout(6, 6)).apply {
            add(form, BorderLayout.NORTH)
            add(categories, BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
        }
        reset()
        if (busy) {
            setBusy(true)
        }
        return JPanel(BorderLayout(8, 8)).apply {
            add(top, BorderLayout.NORTH)
            add(JBScrollPane(outArea), BorderLayout.CENTER)
            add(btns, BorderLayout.SOUTH)
        }
    }

    override fun isModified(): Boolean {
        val c = connection()
        val s = Settings.instance()
        val passwordModified = if (savedPassword != null) c.password != savedPassword else passwordEdited
        return c.url != s.state.url.orEmpty() || c.username != s.state.username.orEmpty() || passwordModified
    }

    override fun apply() {
        val c = connection()
        val s = Settings.instance()
        val previousUsername = s.state.username.orEmpty()
        val needPasswordSave = c.username != previousUsername
            || (if (savedPassword != null) c.password != savedPassword else passwordEdited)
        s.state.url = c.url
        s.state.username = c.username
        if (needPasswordSave) {
            savedPassword = c.password
            passwordEdited = false
            val usernameToSave = c.username
            val passwordToSave = c.password
            ApplicationManager.getApplication().executeOnPooledThread {
                s.savePassword(usernameToSave, passwordToSave)
            }
        }
    }

    override fun reset() {
        val s = Settings.instance()
        loading = true
        try {
            language.selectedIndex = if (s.state.language == "en") 1 else 0
            val selected = SyncCategory.parse(s.state.categories.orEmpty())
            checks.forEach { (category, check) -> check.isSelected = selected.contains(category) }
            urlField.text = s.state.url.orEmpty()
            userField.text = s.state.username.orEmpty()
            passField.text = ""
            savedPassword = null
            passwordEdited = false
            invalidatePreview()
            refreshers.forEach { it() }
            dismissButton?.isVisible = false
            if (SyncApplication.instance().hasPending()) {
                show { pendingMessage() }
            } else {
                show { tr("正在加载本机同步状态...", "Loading local synchronization status...") }
            }
        } finally {
            loading = false
        }

        val generation = ++loadGeneration
        val initialFeedback = feedback
        val configDir = PathManager.getConfigDir()
        ApplicationManager.getApplication().executeOnPooledThread {
            val loadedPassword = runCatching { s.loadPassword() }.getOrDefault("")
            val result = runCatching { SyncStore(configDir).lastResult() }
            ApplicationManager.getApplication().invokeLater({
                if (disposed || generation != loadGeneration) {
                    return@invokeLater
                }
                savedPassword = loadedPassword
                if (!passwordEdited) {
                    loading = true
                    try {
                        passField.text = loadedPassword
                    } finally {
                        loading = false
                    }
                }
                val hasPending = SyncApplication.instance().hasPending()
                val applyResult = result.getOrNull()
                dismissButton?.isVisible = !hasPending && applyResult?.status() == SyncStore.STATUS_INTERRUPTED
                if (!busy && lastPreview == null && feedback === initialFeedback) {
                    show {
                        when {
                            hasPending -> pendingMessage()
                            result.isFailure -> tr("无法读取上次同步结果。", "Could not read the last synchronization result.")
                            applyResult != null -> renderApplyResult(applyResult)
                            else -> tr(
                                "勾选同步内容后，可以预览上传或从云端同步。",
                                "Choose categories, then preview an upload or sync from the cloud."
                            )
                        }
                    }
                }
            }, ModalityState.any())
        }
    }

    override fun disposeUIResources() {
        disposed = true
        loadGeneration++
        invalidatePreview()
        refreshers.clear()
        buttons.clear()
        checks.clear()
        dismissButton = null
        show { "" }
    }

    private fun previewFor(c: Connection, selected: Set<SyncCategory>): Preview? = lastPreview?.takeIf {
        it.connection == c && it.scope == selected
    }

    private fun plugins(selected: Set<SyncCategory>): String =
        if (selected.contains(SyncCategory.PLUGINS)) Settings.exportPluginList() else ""

    private fun testConnection() {
        val snapshot = connection()
        val loadSavedPassword = savedPassword == null && !passwordEdited
        runBg("测试连接", "Testing connection") {
            val c = resolveConnectionForBackground(snapshot, loadSavedPassword)
            val status = client.testConnection(c.url, c.username, c.password)
            Outcome({
                when {
                    !status.snapshotExists() -> tr(
                        "连接成功（云端尚无备份）。",
                        "Connection successful (no remote snapshot yet)."
                    )
                    status.strongEtag() == null -> tr(
                        "连接成功（服务端未返回强 ETag：可从云端同步或下载恢复包，但上传会被拒绝）。",
                        "Connection successful (no strong ETag: sync and restore work, but uploads require a strong ETag)."
                    )
                    else -> tr(
                        "连接成功（云端已有备份，版本 ${status.strongEtag()}）。",
                        "Connection successful (remote snapshot found, version ${status.strongEtag()})."
                    )
                }
            })
        }
    }

    private fun renderPreview(preview: Preview): String = buildString {
        val upload = preview.upload
        if (!upload.remoteExists()) {
            appendLine(tr("云端还没有备份。本次上传会创建备份。", "No cloud backup exists yet. Uploading will create one."))
        } else if (upload.added().isEmpty() && upload.modified().isEmpty() && upload.deleted().isEmpty()) {
            appendLine(tr("所选类别与云端一致。", "The selected categories already match the cloud."))
        } else {
            appendLine(tr("确认上传后，云端将发生以下变更。", "Confirming the upload will make these changes in the cloud."))
        }
        appendLine(
            tr(
                "新增 ${upload.added().size} 项，修改 ${upload.modified().size} 项，删除 ${upload.deleted().size} 项。",
                "${upload.added().size} added, ${upload.modified().size} modified, ${upload.deleted().size} deleted."
            )
        )
        if (upload.clearedCategories().isNotEmpty()) {
            val categories = upload.clearedCategories().joinToString(tr("、", ", ")) { it.label(chinese) }
            appendLine(
                tr(
                    "以下已勾选类别在本机为空，上传会清空云端对应类别：$categories",
                    "These selected categories are empty locally. Uploading will clear them in the cloud: $categories"
                )
            )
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

    private fun saveCurrentIdeSettings(): Boolean = try {
        ApplicationManager.getApplication().saveSettings()
        true
    } catch (_: ProcessCanceledException) {
        show {
            tr(
                "IDE 未能保存当前设置。请保存后重试。",
                "The IDE could not save the current settings. Save them and try again."
            )
        }
        false
    }

    private fun fetchAndPreview() {
        val selected = requireScope() ?: return
        val snapshot = connection()
        val loadSavedPassword = savedPassword == null && !passwordEdited
        val configDir = PathManager.getConfigDir()
        val pluginList = plugins(selected)
        val activeSchemes = try {
            if (!saveCurrentIdeSettings()) return
            IdeSchemeState.names(selected)
        } catch (error: Exception) {
            show(failure(error).render)
            return
        }
        invalidatePreview()
        runBg("正在准备上传预览", "Preparing upload preview") {
            val c = resolveConnectionForBackground(snapshot, loadSavedPassword)
            val remote = client.download(c.url, c.username, c.password)
            val uploadPreview = ConfigStore(configDir).previewUpload(remote, pluginList, selected, activeSchemes)
            val preview = Preview(c, selected, uploadPreview)
            Outcome({ renderPreview(preview) }, preview)
        }
    }

    private fun exportTarget(configDir: Path, defaultFileName: String): Path? {
        val descriptor = FileSaverDescriptor(
            tr("保存设置包", "Save settings ZIP"),
            tr("选择 IDE 配置目录以外的 ZIP 文件路径", "Choose a ZIP location outside the IDE configuration directory"),
            "zip"
        )
        val wrapper = FileChooserFactory.getInstance()
            .createSaveFileDialog(descriptor, outArea)
            .save(null as Path?, defaultFileName)
            ?: return null
        val path = wrapper.file.toPath().toAbsolutePath().normalize()
        if (path.startsWith(configDir)) {
            show { tr("请选择 IDE 配置目录以外的位置。", "Choose a location outside the IDE configuration directory.") }
            return null
        }
        if (Files.exists(path)) {
            show { tr("文件已存在，请选择新文件名。", "The file already exists. Choose a new filename.") }
            return null
        }
        return path
    }

    private fun exportRemote() {
        val selected = requireScope() ?: return
        val snapshot = connection()
        val loadSavedPassword = savedPassword == null && !passwordEdited
        val configDir = PathManager.getConfigDir().toAbsolutePath().normalize()
        val target = exportTarget(configDir, "idea-settings-restore.zip") ?: return
        runBg("正在下载恢复包", "Downloading restore ZIP") {
            val c = resolveConnectionForBackground(snapshot, loadSavedPassword)
            val archive = client.downloadForRestore(c.url, c.username, c.password, selected)
                ?: return@runBg Outcome({ tr("云端还没有可下载的备份。", "There is no cloud backup to download.") })
            ConfigStore(configDir).saveArchive(target, archive)
            Outcome({
                tr(
                    "恢复包已保存到：$target\nIDE 配置目录：$configDir\n请完全退出 IDE，备份配置目录，再解压恢复包并手动复制所需文件。",
                    "Restore ZIP saved to: $target\nIDE configuration directory: $configDir\nExit the IDE completely and back up the configuration directory. Then extract the ZIP and copy the files you need."
                )
            })
        }
    }

    private fun needPreview() = show { tr("上传前请先点击「预览上传变更」。", "Click Preview upload changes before uploading.") }

    private fun uploadLocal() {
        val selected = requireScope() ?: return
        val snapshot = connection()
        val preview = previewFor(snapshot, selected)
            ?: lastPreview?.takeIf { savedPassword == null && !passwordEdited && it.scope == selected && it.connection.url == snapshot.url && it.connection.username == snapshot.username }
        if (preview == null) {
            needPreview()
            return
        }
        val c = preview.connection
        invalidatePreview()
        runBg("正在上传本机设置", "Uploading local settings") {
            SyncApplication.instance().withAvailableStore { store ->
                val context = SyncStore.Context.of(c.url, c.username)
                val etag = preview.upload.upload(client, c.url, c.username, c.password)
                val recorded = runCatching {
                    store.recordUpload(context, preview.upload.uploadedSelection(), selected)
                }.isSuccess
                Outcome({
                    val versionZh = if (etag.isNotEmpty()) "（版本 $etag）" else ""
                    val versionEn = if (etag.isNotEmpty()) " (version $etag)" else ""
                    if (recorded) {
                        tr(
                            "上传成功$versionZh。云端未勾选内容已保留。下次上传前请重新预览。",
                            "Upload successful$versionEn. Unselected cloud content was preserved. Preview again before the next upload."
                        )
                    } else {
                        tr(
                            "上传成功$versionZh，但未能保存本机同步基线。",
                            "Upload successful$versionEn, but the local sync baseline could not be saved."
                        )
                    }
                })
            }
        }
    }

    private fun exportLocal() {
        val selected = requireScope() ?: return
        val configDir = PathManager.getConfigDir().toAbsolutePath().normalize()
        val target = exportTarget(configDir, "idea-settings-local-backup.zip") ?: return
        val pluginList = plugins(selected)
        val activeSchemes = try {
            if (!saveCurrentIdeSettings()) return
            IdeSchemeState.names(selected)
        } catch (error: Exception) {
            show(failure(error).render)
            return
        }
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
        val snapshot = connection()
        val loadSavedPassword = savedPassword == null && !passwordEdited
        val schemes = try {
            if (!saveCurrentIdeSettings()) return
            IdeSchemeState.capture(selected)
        } catch (error: Exception) {
            show(failure(error).render)
            return
        }
        runBg("正在比较本机和云端设置", "Comparing local and cloud settings") {
            val c = resolveConnectionForBackground(snapshot, loadSavedPassword)
            operations.withAvailableStore { store ->
                val context = SyncStore.Context.of(c.url, c.username)
                val remote = client.downloadReadOnly(c.url, c.username, c.password, selected)
                    ?: return@withAvailableStore Outcome({ tr("云端还没有可应用的设置包。", "There is no cloud snapshot to apply.") })
                val local = ConfigStore(PathManager.getConfigDir())
                    .exportSnapshot(null, selected, schemes.mapValues { it.value.current() })
                val plan = SyncPlan(local, remote, selected, store.baseline(context), schemes.mapValues { it.value.available() })
                Outcome({ tr("已完成设置比较。", "Compared the settings.") }, after = { reviewSync(operations, context, plan) })
            }
        }
    }

    private fun dismissInterruptions() {
        runBg("正在清除中断提示", "Dismissing interruption warning") {
            SyncApplication.instance().withAvailableStore { store ->
                store.dismissInterruptions()
            }
            Outcome(
                { tr("已清除旧的中断提示。", "Cleared the stale interruption warning.") },
                after = { dismissButton?.isVisible = false }
            )
        }
    }

    private fun reviewSync(operations: SyncApplication, context: SyncStore.Context, plan: SyncPlan) {
        val conflicts = plan.conflicts()
        val choices = if (conflicts.isEmpty()) {
            emptyMap()
        } else {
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
                val skipped = resolved.skippedActiveSchemes()
                Outcome(
                    {
                        val message = buildString {
                            append(tr("已同步。本机设置无需修改。", "Synchronized. No local settings needed to change."))
                            if (skipped.isNotEmpty()) {
                                appendLine()
                                append(skippedMessage(skipped))
                            }
                        }
                        withPluginList(message, plan.cloudPlugins())
                    },
                    after = { dismissButton?.isVisible = false }
                )
            }
            return
        }

        val added = resolved.changes().count { it.local() == null }
        val deleted = resolved.changes().count { it.cloud() == null }
        val modified = resolved.changes().size - added - deleted
        val summary = buildString {
            append(
                tr(
                    "即将应用云端设置。新增 $added 项，修改 $modified 项，删除 $deleted 项。退出 IDE 时会先备份本机设置。",
                    "Apply cloud settings with $added added, $modified modified, and $deleted deleted. The IDE backs up local settings before it applies the changes on exit."
                )
            )
            if (resolved.changes().any { it.risksActiveSelection() }) {
                append("\n")
                append(tr("当前方案将不可用时，IDE 会改用可用方案。", "IDEA will use an available scheme if the current one is removed."))
            }
            if (resolved.skippedActiveSchemes().isNotEmpty()) {
                append("\n")
                append(skippedMessage(resolved.skippedActiveSchemes()))
            }
        }
        val canRestart = ApplicationManager.getApplication().isRestartCapable
        val restart = tr("立即重启", "Restart now")
        val later = tr("稍后重启", "Restart later")
        val cancel = tr("取消", "Cancel")
        val options = if (canRestart) arrayOf(restart, later, cancel) else arrayOf(later, cancel)
        val defaultIndex = options.indexOf(later)
        val choice = Messages.showDialog(
            outArea,
            summary,
            tr("应用云端设置", "Apply cloud settings"),
            options,
            defaultIndex,
            Messages.getQuestionIcon()
        )
        if (choice < 0 || options[choice] == cancel) {
            show { tr("已取消同步。", "Synchronization canceled.") }
            return
        }
        val restartNow = options[choice] == restart
        val persistConnection = restartNow && isModified()
        val pendingConnection = connection()
        val loadSavedPassword = savedPassword == null && !passwordEdited
        runBg("正在准备应用设置", "Preparing to apply settings") {
            val savedConn = if (persistConnection) {
                persistConnectionOnBackground(pendingConnection, loadSavedPassword)
            } else {
                null
            }
            operations.queue(context, resolved)
            Outcome(
                { withPluginList(pendingMessage(), plan.cloudPlugins()) },
                after = {
                    savedConn?.let {
                        val settings = Settings.instance()
                        settings.state.url = it.url
                        settings.state.username = it.username
                        savedPassword = it.password
                        passwordEdited = false
                    }
                    dismissButton?.isVisible = false
                    if (restartNow) {
                        restartIde()
                    }
                }
            )
        }
    }

    private fun persistConnectionOnBackground(snapshot: Connection, loadSavedPassword: Boolean): Connection {
        val effective = resolveConnectionForBackground(snapshot, loadSavedPassword)
        Settings.instance().savePassword(effective.username, effective.password)
        return effective
    }

    private fun pendingMessage(): String = tr(
        "设置等待应用。请正常退出并重新打开 IDE。再次点击同步可取消本次应用。",
        "Settings are queued. Exit normally and reopen the IDE. Click Sync and apply again to cancel the queued application."
    )

    private fun skippedMessage(skipped: List<SyncCategory>): String {
        val categories = skipped.joinToString(tr("、", ", ")) { it.label(chinese) }
        return tr(
            "云端指定的方案在本机不可用，未更新活动方案：$categories",
            "The requested schemes were unavailable locally. The active scheme setting was skipped for $categories."
        )
    }

    private fun reviewPending(operations: SyncApplication) {
        val restart = tr("立即重启", "Restart now")
        val cancel = tr("取消本次应用", "Cancel queued application")
        val keep = tr("继续等待", "Keep queued")
        val options = if (ApplicationManager.getApplication().isRestartCapable) {
            arrayOf(restart, cancel, keep)
        } else {
            arrayOf(cancel, keep)
        }
        val choice = Messages.showDialog(
            outArea,
            pendingMessage(),
            tr("等待应用设置", "Settings queued"),
            options,
            options.indexOf(keep),
            Messages.getQuestionIcon()
        )
        if (choice < 0) return
        when (options[choice]) {
            cancel -> {
                operations.cancel()
                show { tr("已取消等待应用的设置。", "Canceled the queued settings application.") }
            }
            restart -> {
                if (isModified()) {
                    val pendingConnection = connection()
                    val loadSavedPassword = savedPassword == null && !passwordEdited
                    runBg("正在保存连接配置", "Saving connection settings") {
                        val savedConn = persistConnectionOnBackground(pendingConnection, loadSavedPassword)
                        Outcome({ pendingMessage() }, after = {
                            val settings = Settings.instance()
                            settings.state.url = savedConn.url
                            settings.state.username = savedConn.username
                            savedPassword = savedConn.password
                            passwordEdited = false
                            restartIde()
                        })
                    }
                } else {
                    restartIde()
                }
            }
        }
    }

    private fun restartIde() {
        (ApplicationManager.getApplication() as ApplicationEx).restart(true)
    }

    private fun withPluginList(message: String, list: String?): String = if (list == null) {
        message
    } else {
        "$message\n\n${tr("云端插件清单（仅供查看）", "Cloud plugin list (for reference only)")}\n$list"
    }

    private fun renderApplyResult(result: SyncStore.Result): String = buildString {
        when (result.status()) {
            SyncStore.STATUS_SUCCESS -> {
                if (result.backup().isEmpty() && result.skipped().isNotEmpty()) {
                    appendLine(tr("云端设置已检查，未修改本机文件。", "Cloud settings were checked; no local files were changed."))
                } else {
                    appendLine(tr("云端设置已应用。", "Cloud settings were applied."))
                }
            }
            SyncStore.STATUS_INTERRUPTED -> appendLine(
                tr(
                    "上次应用设置时中断。请检查本机设置和备份后再同步。",
                    "The last settings application was interrupted. Check local settings and the backup before synchronizing again."
                )
            )
            else -> appendLine(
                tr(
                    "上次应用失败。请再次点击同步重试。",
                    "The last application failed. Run synchronization again to retry."
                )
            )
        }
        val safeDetail = asciiDiagnostic(result.detail(), "")
        if (safeDetail.isNotEmpty()) {
            appendLine(safeDetail)
        }
        if (result.skipped().isNotEmpty()) {
            appendLine(skippedMessage(result.skipped()))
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

    private fun asciiDiagnostic(message: String?, fallback: String): String =
        message?.trim()?.takeIf { text -> text.isNotEmpty() && text.all { it.code in 32..126 } } ?: fallback

    private fun failure(e: Exception): Outcome {
        // Platform exception messages may use the OS locale; show only ASCII core diagnostics.
        val detail = asciiDiagnostic(e.message, e.javaClass.simpleName)
        return Outcome({
            tr(
                "操作失败：$detail\n请检查连接和设置包。若已发出上传，请重新预览确认云端结果。",
                "Operation failed: $detail\nCheck the connection and snapshot. If an upload was sent, preview again to confirm the cloud state."
            )
        })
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
                    var result: Outcome? = null
                    try {
                        result = work()
                    } catch (e: ProcessCanceledException) {
                        throw e
                    } catch (e: Exception) {
                        if (e is InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        result = failure(e)
                    } finally {
                        val finalResult = result
                        ApplicationManager.getApplication().invokeLater({
                            activeTask = null
                            activeTaskTitle = null
                            setBusy(false)
                            if (finalResult != null && !disposed && startedRevision == revision) {
                                finalResult.preview?.let { lastPreview = it }
                                show(finalResult.render)
                                finalResult.after?.invoke()
                            }
                        }, ModalityState.any())
                    }
                }
            }
            activeTask = task
            ProgressManager.getInstance().run(task)
        } catch (e: Exception) {
            activeTask = null
            activeTaskTitle = null
            setBusy(false)
            show(failure(e).render)
        }
    }
}
