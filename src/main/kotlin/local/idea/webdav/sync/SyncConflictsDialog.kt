package local.idea.webdav.sync

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.io.IOException
import javax.swing.DefaultCellEditor
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel

internal class SyncConflictsDialog(
    parent: Component,
    private val conflicts: List<SyncPlan.Change>,
    private val chinese: Boolean
) : DialogWrapper(parent, false) {
    private fun tr(zh: String, en: String): String = if (chinese) zh else en

    private val choose = tr("请选择", "Choose")
    private val local = tr("保留本机", "Keep local")
    private val cloud = tr("使用云端", "Use cloud")
    private val columns = arrayOf(
        tr("设置", "Setting"),
        tr("本机", "Local"),
        tr("云端", "Cloud"),
        tr("处理方式", "Resolution")
    )
    private val model = object : DefaultTableModel(columns, 0) {
        override fun isCellEditable(row: Int, column: Int): Boolean = column == RESOLUTION_COLUMN
    }
    private val table = JBTable(model).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        putClientProperty("terminateEditOnFocusLost", true)
        columnModel.getColumn(0).preferredWidth = 310
        columnModel.getColumn(RESOLUTION_COLUMN).cellEditor = DefaultCellEditor(ComboBox(arrayOf(choose, local, cloud)))
    }

    init {
        title = tr("解决设置冲突", "Resolve settings conflicts")
        setOKButtonText(tr("继续", "Continue"))
        setCancelButtonText(tr("取消", "Cancel"))
        conflicts.forEach { change ->
            val remote = if (change.risksActiveSelection()) {
                tr("当前方案将不可用", "Removes the active scheme")
            } else {
                state(change.cloud())
            }
            model.addRow(
                arrayOf(
                    syncPathLabel(change.path(), chinese),
                    state(change.local()),
                    remote,
                    if (change.risksActiveSelection()) local else choose
                )
            )
        }
        init()
        isOKActionEnabled = conflicts.all { it.risksActiveSelection() }
        model.addTableModelListener {
            isOKActionEnabled = (0 until model.rowCount).all { model.getValueAt(it, RESOLUTION_COLUMN) != choose }
        }
    }

    private fun state(bytes: ByteArray?): String =
        if (bytes == null) tr("已删除或不存在", "Deleted or missing") else tr("有内容", "Has content")

    fun choices(): Map<String, SyncPlan.Choice> = conflicts.withIndex().associate { (index, change) ->
        change.path() to if (model.getValueAt(index, RESOLUTION_COLUMN) == local) {
            SyncPlan.Choice.LOCAL
        } else {
            SyncPlan.Choice.CLOUD
        }
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, 8)).apply {
        preferredSize = Dimension(700, 330)
        add(
            JBLabel(
                tr(
                    "逐项选择要保留的版本。选中一行可查看内容差异。",
                    "Choose which version to keep for each setting. Select a row to inspect its differences."
                )
            ),
            BorderLayout.NORTH
        )
        add(JBScrollPane(table), BorderLayout.CENTER)
        val compare = JButton(tr("查看差异", "View diff")).apply {
            isEnabled = false
            addActionListener {
                val row = table.selectedRow
                if (row in conflicts.indices) {
                    compare(conflicts[row])
                }
            }
        }
        table.selectionModel.addListSelectionListener { compare.isEnabled = table.selectedRow >= 0 }
        add(JPanel(BorderLayout()).apply { add(compare, BorderLayout.WEST) }, BorderLayout.SOUTH)
    }

    private fun compare(change: SyncPlan.Change) {
        val factory = DiffContentFactory.getInstance()
        val type = FileTypeManager.getInstance().getFileTypeByFileName(change.path().substringAfterLast('/'))
        fun content(data: ByteArray?) = if (data == null) {
            factory.createEmpty()
        } else {
            factory.createFromBytes(null, data, type, change.path())
        }
        try {
            DiffManager.getInstance().showDiff(
                null,
                SimpleDiffRequest(
                    syncPathLabel(change.path(), chinese),
                    content(change.local()),
                    content(change.cloud()),
                    tr("本机", "Local"),
                    tr("云端", "Cloud")
                )
            )
        } catch (error: IOException) {
            Messages.showErrorDialog(table, tr("无法打开差异视图。", "Could not open the diff."), title)
        }
    }

    companion object {
        private const val RESOLUTION_COLUMN = 3
    }
}

internal fun syncPathLabel(path: String, chinese: Boolean): String = when (SyncCategory.selectionCategory(path)) {
    SyncCategory.KEYMAPS -> if (chinese) "当前快捷键方案" else "Active keymap"
    SyncCategory.COLORS -> if (chinese) "当前编辑器配色方案" else "Active editor color scheme"
    else -> path
}
