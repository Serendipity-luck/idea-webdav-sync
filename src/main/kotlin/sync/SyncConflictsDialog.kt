package sync

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ui.DialogWrapper
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import javax.swing.*
import javax.swing.table.DefaultTableModel

internal class SyncConflictsDialog(
    parent: Component,
    private val conflicts: List<SyncPlan.Change>,
    private val chinese: Boolean
) : DialogWrapper(parent, false) {
    private fun tr(zh: String, en: String) = if (chinese) zh else en
    private val choose = tr("请选择", "Choose")
    private val local = tr("保留本机", "Keep local")
    private val cloud = tr("使用云端", "Use cloud")
    private val columns = arrayOf(tr("设置", "Setting"), tr("本机", "Local"), tr("云端", "Cloud"), tr("处理方式", "Resolution"))
    private val model = object : DefaultTableModel(columns, 0) {
        override fun isCellEditable(row: Int, column: Int) = column == 3
    }
    private val table = JTable(model).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        putClientProperty("terminateEditOnFocusLost", true)
        columnModel.getColumn(0).preferredWidth = 310
        columnModel.getColumn(3).cellEditor = DefaultCellEditor(JComboBox(arrayOf(choose, local, cloud)))
    }

    init {
        title = tr("解决设置冲突", "Resolve settings conflicts")
        setOKButtonText(tr("继续", "Continue"))
        setCancelButtonText(tr("取消", "Cancel"))
        conflicts.forEach { change ->
            val remote = if (change.risksActiveSelection()) tr("当前方案将不可用", "Removes the active scheme") else state(change.cloud())
            model.addRow(arrayOf(syncPathLabel(change.path(), chinese), state(change.local()), remote,
                if (change.risksActiveSelection()) local else choose))
        }
        init()
        isOKActionEnabled = conflicts.all { it.risksActiveSelection() }
        model.addTableModelListener {
            isOKActionEnabled = (0 until model.rowCount).all { model.getValueAt(it, 3) != choose }
        }
    }

    private fun state(bytes: ByteArray?) = if (bytes == null) tr("已删除或不存在", "Deleted or missing") else tr("有内容", "Has content")

    fun choices() = conflicts.withIndex().associate { (index, change) ->
        change.path() to if (model.getValueAt(index, 3) == local) SyncPlan.Choice.LOCAL else SyncPlan.Choice.CLOUD
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, 8)).apply {
        preferredSize = Dimension(700, 330)
        add(JLabel(tr("逐项选择要保留的版本。选中一行可查看内容差异。",
            "Choose which version to keep for each setting. Select a row to inspect its differences.")), BorderLayout.NORTH)
        add(JScrollPane(table), BorderLayout.CENTER)
        val compare = JButton(tr("查看差异", "View diff")).apply {
            isEnabled = false
            addActionListener { compare(conflicts[table.selectedRow]) }
        }
        table.selectionModel.addListSelectionListener { compare.isEnabled = table.selectedRow >= 0 }
        add(JPanel(BorderLayout()).apply { add(compare, BorderLayout.WEST) }, BorderLayout.SOUTH)
    }

    private fun compare(change: SyncPlan.Change) {
        val factory = DiffContentFactory.getInstance()
        val type = FileTypeManager.getInstance().getFileTypeByFileName(change.path().substringAfterLast('/'))
        fun content(data: ByteArray?) = if (data == null) factory.createEmpty()
            else factory.createFromBytes(null, data, type, change.path())
        try {
            DiffManager.getInstance().showDiff(null, SimpleDiffRequest(
                syncPathLabel(change.path(), chinese), content(change.local()), content(change.cloud()),
                tr("本机", "Local"), tr("云端", "Cloud")
            ))
        } catch (error: java.io.IOException) {
            JOptionPane.showMessageDialog(table, tr("无法打开差异视图。", "Could not open the diff."), title, JOptionPane.ERROR_MESSAGE)
        }
    }
}

internal fun syncPathLabel(path: String, chinese: Boolean): String = when (SyncCategory.selectionCategory(path)) {
    SyncCategory.KEYMAPS -> if (chinese) "当前快捷键方案" else "Active keymap"
    SyncCategory.COLORS -> if (chinese) "当前编辑器配色方案" else "Active editor color scheme"
    else -> path
}
