package flowdoc.plugin.toolwindow

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import flowdoc.core.model.CodeUnit
import flowdoc.core.model.HttpEndpoint
import flowdoc.plugin.services.FlowIndexListener
import flowdoc.plugin.services.FlowIndexNotifier
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.util.FlowDocLogger
import java.awt.BorderLayout
import java.awt.Color
import java.awt.event.ItemEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private val log = FlowDocLogger.getLogger("idea/FlowOverviewPanel")

/**
 * 流程总览面板（Tool Window「流程总览」标签页）。
 *
 * 以树形展示所有带 @flow 注解的方法，支持按分组/类/包切换视图，支持关键词过滤。
 * - BY_GROUP：仅展示带 @flow.group 的 HTTP 入口方法，按 group 名分组
 * - BY_CLASS：展示所有注解方法，按类名分组
 * - BY_PACKAGE：展示所有注解方法，按包名分组
 *
 * 布局：
 * ┌─────────────────────────────────────────┐
 * │ 🔍 搜索…                      [分组方式]│  ← 搜索栏 + 分组选择
 * ├─────────────────────────────────────────┤
 * │ 📁 认证模块                          2  │  ← 分组节点
 * │   📄 GET /api/auth/sms  发送验证码  …   │  ← HTTP badge + 摘要 + 类#方法
 * ├─────────────────────────────────────────┤
 * │ 4 个流程  ·  2 个分组             [↺]  │  ← 状态栏
 * └─────────────────────────────────────────┘
 */
class FlowOverviewPanel(private val project: Project) : JPanel(BorderLayout()) {

    private enum class GroupMode(val label: String) {
        BY_GROUP("按分组"),
        BY_CLASS("按类"),
        BY_PACKAGE("按包")
    }

    /** 流程条目（叶节点数据） */
    private data class FlowEntry(
        val summary: String,
        val flowId: String,
        val methodName: String,
        val simpleClassName: String,
        val qualifiedClassName: String,
        val packageName: String,
        val httpEndpoint: HttpEndpoint?,
        val group: String,
        val tags: List<String>
    )

    private val allEntries = mutableListOf<FlowEntry>()

    private val rootNode  = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(rootNode)

    private val tree = JTree(treeModel).apply {
        isRootVisible    = false
        showsRootHandles = true
        rowHeight        = JBUI.scale(26)
        cellRenderer     = FlowTreeCellRenderer()
        border           = JBUI.Borders.empty(2, 0)
    }

    private val searchField = SearchTextField(true).apply {
        textEditor.emptyText.text = "搜索流程名称或方法…"
    }

    private val groupModeCombo = ComboBox(GroupMode.values()).apply {
        renderer = SimpleListCellRenderer.create("") { it?.label ?: "" }
    }

    private val statusLabel = JLabel("").apply {
        border     = JBUI.Borders.empty(0, 6)
        font       = JBUI.Fonts.smallFont()
        foreground = JBColor.GRAY
    }

    init {
        ToolTipManager.sharedInstance().registerComponent(tree)
        ToolTipManager.sharedInstance().setDismissDelay(30_000)

        searchField.textEditor.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent)  = applyFilter()
            override fun removeUpdate(e: DocumentEvent)  = applyFilter()
            override fun changedUpdate(e: DocumentEvent) = applyFilter()
        })

        groupModeCombo.addItemListener { e ->
            if (e.stateChange == ItemEvent.SELECTED) applyFilter()
        }

        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val path  = tree.getPathForLocation(e.x, e.y) ?: return
                val node  = path.lastPathComponent as? DefaultMutableTreeNode ?: return
                val entry = node.userObject as? FlowEntry ?: return
                log.debug("FlowOverviewPanel: navigate to flowId=${entry.flowId}")
                FlowToolWindowHelper.showDiagram(project, entry.flowId)
            }
        })

        val refreshAction = object : AnAction("刷新", "重新加载流程索引", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) {
                rebuildData()
                applyFilter()
            }
        }
        val toolbar = ActionManager.getInstance().createActionToolbar(
            ActionPlaces.TOOLWINDOW_TOOLBAR_BAR,
            DefaultActionGroup(refreshAction),
            true
        ).also { it.targetComponent = this }

        val topBar = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 6, 2, 6)
            val comboWrapper = JPanel(BorderLayout()).apply {
                isOpaque = false
                border   = JBUI.Borders.emptyLeft(4)
                add(groupModeCombo, BorderLayout.CENTER)
            }
            add(searchField,  BorderLayout.CENTER)
            add(comboWrapper, BorderLayout.EAST)
        }

        val bottomBar = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(
                BorderFactory.createMatteBorder(1, 0, 0, 0, JBColor.border()),
                JBUI.Borders.empty(2, 4)
            )
            add(statusLabel,       BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }

        add(topBar,             BorderLayout.NORTH)
        add(JBScrollPane(tree), BorderLayout.CENTER)
        add(bottomBar,          BorderLayout.SOUTH)

        project.messageBus.connect().subscribe(FlowIndexNotifier.TOPIC, FlowIndexListener { _ ->
            ApplicationManager.getApplication().invokeLater {
                rebuildData()
                applyFilter()
            }
        })

        rebuildData()
        applyFilter()
    }

    /** 从索引重建原始条目列表，不操作 UI。 */
    private fun rebuildData() {
        allEntries.clear()
        val flowProject = FlowProjectService.getInstance(project).flowProject ?: return
        flowProject.units.values
            .filterIsInstance<CodeUnit.MethodUnit>()
            .filter { it.annotations.isNotEmpty() }
            .forEach { unit ->
                val ann            = unit.annotations.first()
                // unit.id 格式：com.example.pkg.ClassName.methodName
                val qualifiedClass = unit.id.substringBeforeLast('.')
                allEntries.add(FlowEntry(
                    summary          = ann.summary.ifBlank { unit.name },
                    flowId           = ann.flowId,
                    methodName       = unit.name,
                    simpleClassName  = qualifiedClass.substringAfterLast('.'),
                    qualifiedClassName = qualifiedClass,
                    packageName      = qualifiedClass.substringBeforeLast('.', ""),
                    httpEndpoint     = unit.httpEndpoint,
                    group            = ann.group,
                    tags             = ann.tags
                ))
            }
    }

    /** 按关键词过滤 + 按当前分组模式重建树（必须在 EDT 上调用）。 */
    private fun applyFilter() {
        rootNode.removeAllChildren()

        if (FlowProjectService.getInstance(project).flowProject == null) {
            statusLabel.text = "索引尚未就绪…"
            treeModel.reload()
            return
        }

        if (allEntries.isEmpty()) {
            statusLabel.text = "未找到带 @flow 注解的方法"
            treeModel.reload()
            return
        }

        val keyword = searchField.text.trim().lowercase()
        val mode    = groupModeCombo.selectedItem as? GroupMode ?: GroupMode.BY_GROUP

        val byKeyword = if (keyword.isEmpty()) allEntries else allEntries.filter { e ->
            e.summary.lowercase().contains(keyword) ||
            e.methodName.lowercase().contains(keyword) ||
            e.simpleClassName.lowercase().contains(keyword) ||
            e.httpEndpoint?.path?.lowercase()?.contains(keyword) == true ||
            e.flowId.lowercase().contains(keyword) ||
            e.tags.any { it.lowercase().contains(keyword) }
        }

        // BY_GROUP 只展示有 @flow.group 的入口方法
        val forGrouping = if (mode == GroupMode.BY_GROUP) byKeyword.filter { it.group.isNotBlank() }
                          else byKeyword

        val grouped: Map<String, List<FlowEntry>> = when (mode) {
            GroupMode.BY_GROUP   -> forGrouping.groupBy { it.group }
            GroupMode.BY_CLASS   -> forGrouping.groupBy { it.simpleClassName }
            GroupMode.BY_PACKAGE -> forGrouping.groupBy { it.packageName.ifBlank { "（默认包）" } }
        }

        var matched = 0
        grouped.entries.sortedBy { it.key }.forEach { (group, entries) ->
            val groupNode = DefaultMutableTreeNode(group)
            entries.sortedBy { it.summary }.forEach { entry ->
                groupNode.add(DefaultMutableTreeNode(entry))
                matched++
            }
            rootNode.add(groupNode)
        }

        val total  = allEntries.size
        val groups = rootNode.childCount
        val unit   = if (mode == GroupMode.BY_GROUP) "流程" else "方法"
        val grpLabel = when (mode) {
            GroupMode.BY_GROUP   -> "分组"
            GroupMode.BY_CLASS   -> "个类"
            GroupMode.BY_PACKAGE -> "个包"
        }
        statusLabel.text = when {
            keyword.isEmpty() -> "$matched 个$unit  ·  $groups $grpLabel"
            matched == 0      -> "无匹配结果"
            else              -> "已过滤：$matched / $total 个$unit"
        }

        treeModel.reload()
        for (i in 0 until rootNode.childCount) {
            tree.expandPath(TreePath(treeModel.getPathToRoot(rootNode.getChildAt(i))))
        }
    }

    /** 节点渲染器：分组节点粗体 + 计数；条目节点显示摘要 + 标签 + HTTP badge + 类#方法（灰色）。 */
    private class FlowTreeCellRenderer : ColoredTreeCellRenderer() {

        private val groupStyle   = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, null)
        private val countStyle   = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor.GRAY)
        private val summaryStyle = SimpleTextAttributes.REGULAR_ATTRIBUTES
        private val metaStyle    = SimpleTextAttributes(
            SimpleTextAttributes.STYLE_SMALLER,
            JBColor(Color(0x909090), Color(0x787878))
        )
        // 标签样式：绿松石色（亮色/暗色主题各一个色值），区别于 HTTP method 的彩色 badge
        private val tagStyle     = SimpleTextAttributes(
            SimpleTextAttributes.STYLE_SMALLER,
            JBColor(Color(0x0d7377), Color(0x4db6ac))
        )

        override fun customizeCellRenderer(
            tree: JTree, value: Any, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean
        ) {
            val node = value as? DefaultMutableTreeNode ?: return
            when (val obj = node.userObject) {
                is FlowEntry -> renderEntry(obj)
                is String    -> renderGroup(obj, node.childCount)
            }
        }

        private fun renderEntry(entry: FlowEntry) {
            icon = AllIcons.Nodes.Method

            // summary 优先，作为主要标识
            append(entry.summary.ifBlank { entry.methodName }, summaryStyle)

            // 标签紧跟 summary，用 #tag 徽章形式展示
            for (tag in entry.tags) {
                append("  ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append("#$tag", tagStyle)
            }

            // HTTP badge 作为次要信息跟在标签后
            if (entry.httpEndpoint != null) {
                val httpStyle = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, httpColor(entry.httpEndpoint.method))
                append("  ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(entry.httpEndpoint.method, httpStyle)
                append(" ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(entry.httpEndpoint.path, metaStyle)
            }

            append("  ${entry.simpleClassName}#${entry.methodName}", metaStyle)

            toolTipText = buildTooltip(entry)
        }

        private fun renderGroup(name: String, count: Int) {
            icon        = AllIcons.Nodes.Folder
            toolTipText = null
            append(name, groupStyle)
            append("  $count", countStyle)
        }

        private fun buildTooltip(entry: FlowEntry): String {
            val sb = StringBuilder("<html>")
            if (entry.summary.isNotBlank()) {
                sb.append("<b>").append(esc(entry.summary)).append("</b><br>")
            }
            if (entry.tags.isNotEmpty()) {
                sb.append("<font color='#0d7377'>")
                entry.tags.joinTo(sb, " ") { "#${esc(it)}" }
                sb.append("</font><br>")
            }
            if (entry.httpEndpoint != null) {
                sb.append("<font color='").append(httpHex(entry.httpEndpoint.method)).append("'>")
                sb.append("<b>").append(entry.httpEndpoint.method).append("</b></font>")
                sb.append(" ").append(esc(entry.httpEndpoint.path)).append("<br>")
            }
            sb.append(esc(entry.qualifiedClassName)).append("#").append(esc(entry.methodName))
            if (entry.flowId.isNotBlank()) {
                sb.append("<br><font color='gray'>flowId: ").append(esc(entry.flowId)).append("</font>")
            }
            sb.append("</html>")
            return sb.toString()
        }

        private fun httpColor(method: String): JBColor = when (method.uppercase()) {
            "GET"    -> JBColor(Color(0x0B7A0B), Color(0x6AAB73))
            "POST"   -> JBColor(Color(0xB05A00), Color(0xCB8B3E))
            "PUT"    -> JBColor(Color(0x0055A0), Color(0x5894CF))
            "DELETE" -> JBColor(Color(0xA00000), Color(0xC77070))
            "PATCH"  -> JBColor(Color(0x6B00A0), Color(0xA87BB5))
            else     -> JBColor.GRAY
        }

        private fun httpHex(method: String): String = when (method.uppercase()) {
            "GET"    -> "#0B7A0B"
            "POST"   -> "#B05A00"
            "PUT"    -> "#0055A0"
            "DELETE" -> "#A00000"
            "PATCH"  -> "#6B00A0"
            else     -> "#888888"
        }

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
