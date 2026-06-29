package flowdoc.plugin.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import flowdoc.core.model.CodeDiagramOutput
import flowdoc.core.model.CodeGraph
import flowdoc.core.model.CodeNodeType
import flowdoc.core.render.CodeDiagramType
import flowdoc.core.render.CodeGraphRenderer
import flowdoc.core.render.CodeRenderConfig
import flowdoc.plugin.codeview.CodeGraphService
import flowdoc.plugin.codeview.PsiCodeGraphBuilder
import flowdoc.plugin.services.FlowIndexListener
import flowdoc.plugin.services.FlowIndexNotifier
import flowdoc.plugin.util.FlowDocLogger
import flowdoc.plugin.viewer.DiagramViewerProvider
import flowdoc.plugin.viewer.MermaidViewerProvider
import java.awt.BorderLayout
import java.awt.event.ActionListener
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel

private val log = FlowDocLogger.getLogger("idea/CodeGraphPanel")

/**
 * 代码结构图面板（Tool Window 的"代码结构"标签页）。
 *
 * 布局：
 * ┌──────────────────────────────────────────────────────────────┐
 * │  [范围 ▼]  [图表类型 ▼]  [< 后退]  [刷新]   breadcrumb      │  ← 工具栏
 * ├──────────────────────────────────────────────────────────────┤
 * │                                                              │
 * │              JCEF Mermaid 渲染区域                            │
 * │                                                              │
 * └──────────────────────────────────────────────────────────────┘
 *
 * 交互：
 * - 叶节点（方法/字段）点击 → 跳转到源码
 * - 类节点点击 → 展开/折叠显示成员子图
 * - 包节点点击 → 切换到该包的类继承视图（后退恢复）
 */
class CodeGraphPanel(
    private val project: Project,
    private val viewerProvider: DiagramViewerProvider = MermaidViewerProvider
) : JPanel(BorderLayout()) {

    private val browser = JBCefBrowser()
    private val navigateQuery: JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val drillQuery: JBCefJSQuery    = JBCefJSQuery.create(browser as JBCefBrowserBase)

    private val scopeCombo = JComboBox(arrayOf("当前文件", "当前包", "整个项目"))
    private val typeCombo  = JComboBox(arrayOf("类继承", "调用图", "包结构"))
    private val backBtn    = JButton("< 后退")
    private val refreshBtn = JButton("刷新")
    private val breadcrumb = JLabel("")

    // Mutable view state (EDT only)
    private var currentGraph: CodeGraph? = null
    private var currentOutput: CodeDiagramOutput? = null
    private val expandedNodeIds = mutableSetOf<String>()   // CodeGraph node IDs currently expanded
    private var currentFocusNodeId: String? = null          // for package drill-down focus
    private var diagramPageReady = false                    // whether current browser page has window.flowdocUpdate

    // History stack: lambdas to restore previous view
    private val history = ArrayDeque<() -> Unit>()

    // Flag to suppress combo listener re-entrancy when updating combos programmatically
    private var suppressComboActions = false

    // Combo listeners stored as references for removal
    private val scopeListener = ActionListener { if (!suppressComboActions) onScopeOrTypeChanged() }
    private val typeListener  = ActionListener { if (!suppressComboActions) onScopeOrTypeChanged() }

    init {
        backBtn.isEnabled = false

        val toolbar = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(scopeCombo)
            add(typeCombo)
            add(backBtn)
            add(refreshBtn)
            add(breadcrumb)
        }
        add(toolbar, BorderLayout.NORTH)
        add(browser.component, BorderLayout.CENTER)

        scopeCombo.addActionListener(scopeListener)
        typeCombo.addActionListener(typeListener)
        backBtn.addActionListener  { popHistory() }
        refreshBtn.addActionListener { onScopeOrTypeChanged() }

        // JS → Java: navigate to source (leaf nodes)
        navigateQuery.addHandler { sanitizedId ->
            currentOutput?.nodeLinks?.get(sanitizedId)?.let { loc ->
                ApplicationManager.getApplication().invokeLater {
                    VirtualFileManager.getInstance().findFileByNioPath(loc.file)?.let { vFile ->
                        OpenFileDescriptor(project, vFile, loc.startLine - 1, 0).navigate(true)
                    }
                }
            }
            null
        }

        // JS → Java: drill-down click (drillable nodes)
        drillQuery.addHandler { sanitizedId ->
            val graphNodeId = currentOutput?.diagramToGraphId?.get(sanitizedId)
            if (graphNodeId != null) {
                ApplicationManager.getApplication().invokeLater {
                    handleDrillClick(graphNodeId)
                }
            }
            null
        }

        // Listen to file editor changes to update "当前文件" scope
        project.messageBus.connect().subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (scopeCombo.selectedIndex == 0 && !suppressComboActions) {
                        event.newFile?.let { onCurrentFileChanged(it) }
                    }
                }
            }
        )

        // Refresh annotation enrichment when index rebuilds
        project.messageBus.connect().subscribe(FlowIndexNotifier.TOPIC, FlowIndexListener {
            if (currentGraph != null) {
                ApplicationManager.getApplication().invokeLater { onScopeOrTypeChanged() }
            }
        })

        browser.loadHTML(placeholderHtml())
        log.debug("CodeGraphPanel: initialized for project='${project.name}'")
    }

    // ── Drill-down ────────────────────────────────────────────────────────────

    private fun handleDrillClick(graphNodeId: String) {
        val graph = currentGraph ?: return
        val node = graph.node(graphNodeId) ?: return

        when (node.type) {
            CodeNodeType.PACKAGE -> drillIntoPackage(node.qualifiedName)
            CodeNodeType.CLASS, CodeNodeType.INTERFACE, CodeNodeType.ENUM -> {
                // Toggle expand/collapse members inline
                if (graphNodeId in expandedNodeIds) expandedNodeIds.remove(graphNodeId)
                else expandedNodeIds.add(graphNodeId)
                renderCurrentGraph(inPlace = true)
            }
            else -> Unit
        }
    }

    /** Narrow scope to the given package → switch to CLASS_HIERARCHY, push history. */
    private fun drillIntoPackage(packageName: String) {
        val prevGraph    = currentGraph
        val prevOutput   = currentOutput
        val prevExpanded = expandedNodeIds.toSet()
        val prevFocus    = currentFocusNodeId
        val prevTypeIdx  = typeCombo.selectedIndex
        val prevBreadcrumb = breadcrumb.text

        history.addLast {
            currentGraph  = prevGraph
            currentOutput = prevOutput
            expandedNodeIds.clear(); expandedNodeIds.addAll(prevExpanded)
            currentFocusNodeId = prevFocus
            suppressComboActions = true
            typeCombo.selectedIndex = prevTypeIdx
            suppressComboActions = false
            breadcrumb.text = prevBreadcrumb
            renderCurrentGraph()
            backBtn.isEnabled = history.isNotEmpty()
        }
        backBtn.isEnabled = true

        breadcrumb.text = "  $packageName"
        suppressComboActions = true
        typeCombo.selectedIndex = 0   // CLASS_HIERARCHY
        suppressComboActions = false
        expandedNodeIds.clear()
        currentFocusNodeId = null

        buildAndRenderAsync(
            loadingText = "正在分析包 $packageName …",
            builder = {
                val ann = CodeGraphService.getInstance(project).getAnnotationMap()
                PsiCodeGraphBuilder.buildForPackage(packageName, project, ann)
            }
        )
    }

    // ── Scope changes ─────────────────────────────────────────────────────────

    private fun onScopeOrTypeChanged() {
        expandedNodeIds.clear()
        currentFocusNodeId = null
        history.clear()
        backBtn.isEnabled = false
        refreshCurrentScope()
    }

    private fun onCurrentFileChanged(vFile: VirtualFile) {
        expandedNodeIds.clear()
        currentFocusNodeId = null
        buildForVirtualFile(vFile)
    }

    private fun refreshCurrentScope() {
        when (scopeCombo.selectedIndex) {
            0 -> {
                val file = FileEditorManager.getInstance(project).selectedEditor?.file
                if (file == null) { browser.loadHTML(placeholderHtml()); return }
                buildForVirtualFile(file)
            }
            1 -> buildForCurrentPackage()
            else -> buildForProject()
        }
    }

    private fun buildForVirtualFile(vFile: VirtualFile) {
        breadcrumb.text = "  ${vFile.nameWithoutExtension}"
        buildAndRenderAsync(
            loadingText = "正在分析 ${vFile.name} …",
            builder = {
                val psiFile = PsiManager.getInstance(project).findFile(vFile) as? PsiJavaFile
                    ?: return@buildAndRenderAsync null
                val ann = CodeGraphService.getInstance(project).getAnnotationMap()
                PsiCodeGraphBuilder.buildForFile(psiFile, ann)
            }
        )
    }

    private fun buildForCurrentPackage() {
        val vFile = FileEditorManager.getInstance(project).selectedEditor?.file
        val packageName: String? = if (vFile != null) {
            try {
                ReadAction.compute<String?, Exception> {
                    (PsiManager.getInstance(project).findFile(vFile) as? PsiJavaFile)?.packageName
                }
            } catch (e: Exception) { null }
        } else null

        if (packageName.isNullOrBlank()) {
            browser.loadHTML(placeholderHtml("无法确定当前包，请先打开一个 Java 文件"))
            return
        }
        breadcrumb.text = "  $packageName"
        buildAndRenderAsync(
            loadingText = "正在分析包 $packageName …",
            builder = {
                val ann = CodeGraphService.getInstance(project).getAnnotationMap()
                PsiCodeGraphBuilder.buildForPackage(packageName, project, ann)
            }
        )
    }

    private fun buildForProject() {
        breadcrumb.text = "  ${project.name}"
        buildAndRenderAsync(
            loadingText = "正在分析整个项目 …",
            builder = {
                val ann = CodeGraphService.getInstance(project).getAnnotationMap()
                PsiCodeGraphBuilder.buildProjectOverview(project, ann)
            }
        )
    }

    // ── Async graph building ──────────────────────────────────────────────────

    private fun buildAndRenderAsync(loadingText: String, builder: () -> CodeGraph?) {
        diagramPageReady = false
        browser.loadHTML(loadingHtml(loadingText))
        ApplicationManager.getApplication().executeOnPooledThread {
            val graph = try {
                ReadAction.compute<CodeGraph?, Exception> { builder() }
            } catch (e: Exception) {
                log.warn("buildAndRenderAsync failed: ${e.message}")
                ApplicationManager.getApplication().invokeLater {
                    browser.loadHTML(errorHtml("构建图失败：${e.message}"))
                }
                return@executeOnPooledThread
            }

            ApplicationManager.getApplication().invokeLater {
                if (graph == null || graph.nodes.isEmpty()) {
                    browser.loadHTML(placeholderHtml("未找到可分析的代码"))
                    return@invokeLater
                }
                currentGraph = graph
                renderCurrentGraph()
            }
        }
    }

    // ── Render ────────────────────────────────────────────────────────────────

    private fun renderCurrentGraph(inPlace: Boolean = false) {
        val graph = currentGraph ?: return
        val config = CodeRenderConfig(
            diagramType = when (typeCombo.selectedIndex) {
                1    -> CodeDiagramType.CALL_GRAPH
                2    -> CodeDiagramType.PACKAGE_MAP
                else -> CodeDiagramType.CLASS_HIERARCHY
            },
            focusNodeId      = currentFocusNodeId,
            expandedNodeIds  = expandedNodeIds.toSet()
        )
        log.debug("renderCurrentGraph: type=${config.diagramType}, focus=${config.focusNodeId}, expanded=${expandedNodeIds.size}, inPlace=$inPlace")
        val output = CodeGraphRenderer.render(graph, config)
        currentOutput = output
        if (inPlace && diagramPageReady) {
            updateDiagramInPlace(output)
        } else {
            diagramPageReady = true
            browser.loadHTML(buildDiagramHtml(output))
        }
    }

    private fun updateDiagramInPlace(output: CodeDiagramOutput) {
        val code = output.diagramCode
            .replace("\\", "\\\\")
            .replace("`", "\\`")
        val navigable = output.nodeLinks.keys.joinToString(",", "[", "]") { "\"$it\"" }
        val drillable = output.drillableNodeIds.joinToString(",", "[", "]") { "\"$it\"" }
        val expanded  = output.expandedMermaidNodeIds.joinToString(",", "[", "]") { "\"$it\"" }
        val js = "window.flowdocUpdate(`$code`,$navigable,$drillable,$expanded);"
        browser.cefBrowser.executeJavaScript(js, "", 0)
    }

    // ── History navigation ────────────────────────────────────────────────────

    private fun popHistory() {
        if (history.isEmpty()) return
        val restore = history.removeLast()
        backBtn.isEnabled = history.isNotEmpty()
        restore()
    }

    // ── HTML templates ────────────────────────────────────────────────────────

    private fun buildDiagramHtml(output: CodeDiagramOutput): String {
        val navigableJson  = output.nodeLinks.keys.joinToString(",", "[", "]") { "\"$it\"" }
        val drillableJson  = output.drillableNodeIds.joinToString(",", "[", "]") { "\"$it\"" }
        val expandedJson   = output.expandedMermaidNodeIds.joinToString(",", "[", "]") { "\"$it\"" }
        val navigateBridge = navigateQuery.inject("sanitizedId", "function(r){}", "function(e){}")
        val drillBridge    = drillQuery.inject("sanitizedId", "function(r){}", "function(e){}")

        // onSvgReadyJs 仅负责首次渲染后注册事件，调用下方 extraJs 定义的函数
        val onSvgReadyJs =
            "window._fdRegisterHandlers(svgEl, $navigableJson, $drillableJson, $expandedJson);"

        // extraJs 定义可复用的 handler 注册函数 + 原地更新函数（保留视角）
        val extraJs = """
            window._fdRegisterHandlers = function(svgEl, navigable, drillable, expanded) {
                if (!svgEl) return;
                svgEl.querySelectorAll('g.node[id]').forEach(function(nodeEl) {
                    var m = nodeEl.id.match(/^flowchart-(.+)-\d+${'$'}/);
                    if (!m) return;
                    var mid = m[1];
                    if (drillable.indexOf(mid) >= 0) {
                        var isExp = expanded.indexOf(mid) >= 0;
                        nodeEl.style.cursor = isExp ? 'zoom-out' : 'zoom-in';
                        nodeEl.title = isExp ? '点击折叠' : '点击展开';
                        nodeEl.addEventListener('click', function(e) {
                            if (window._fdDragMoved) return;
                            e.stopPropagation();
                            var sanitizedId = mid;
                            $drillBridge
                        });
                    } else if (navigable.indexOf(mid) >= 0) {
                        nodeEl.style.cursor = 'pointer';
                        nodeEl.title = '点击跳转源码';
                        nodeEl.addEventListener('click', function(e) {
                            if (window._fdDragMoved) return;
                            e.stopPropagation();
                            var sanitizedId = mid;
                            $navigateBridge
                        });
                    }
                });
            };
            window.flowdocUpdate = function(code, navigable, drillable, expanded) {
                var pz = window._panZoom;
                var savedPan  = pz ? pz.getPan()  : null;
                var savedZoom = pz ? pz.getZoom() : null;
                if (pz) { pz.destroy(); window._panZoom = null; }
                mermaid.render('fd-u' + Date.now(), code).then(function(res) {
                    var diagramEl = document.getElementById('diagram');
                    diagramEl.innerHTML = res.svg || res;
                    var svgEl = diagramEl.querySelector('svg');
                    if (!svgEl) return;
                    svgEl.style.maxWidth = 'none';
                    window._fdRegisterHandlers(svgEl, navigable, drillable, expanded);
                    if (typeof svgPanZoom !== 'undefined') {
                        var newPz = svgPanZoom(svgEl, {
                            zoomEnabled:true, panEnabled:true, controlIconsEnabled:false,
                            minZoom:0.05, maxZoom:20, zoomScaleSensitivity:0.25,
                            dblClickZoomEnabled:false, mouseWheelZoomEnabled:true,
                            preventMouseEventsDefault:false,
                            fit: savedZoom === null, center: savedZoom === null
                        });
                        window._panZoom = newPz;
                        if (savedZoom !== null) { newPz.zoom(savedZoom); newPz.pan(savedPan); }
                    }
                }).catch(function(err) {
                    var errEl = document.getElementById('err');
                    errEl.innerHTML = '<b>渲染失败</b><br><code style="font-size:11px">' + err.message + '</code>';
                    errEl.style.display = 'block';
                });
            };
        """.trimIndent()

        return viewerProvider.buildHtml(output.toRenderedDiagram(), onSvgReadyJs, extraJs)
    }

    private fun placeholderHtml(msg: String = "选择范围后查看代码结构图") = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{background:#2b2b2b;color:#6c7178;display:flex;align-items:center;
          justify-content:center;height:100vh;margin:0;
          font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;}</style>
        </head><body><p>$msg</p></body></html>
    """.trimIndent()

    private fun loadingHtml(msg: String) = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{background:#2b2b2b;color:#6c7178;display:flex;align-items:center;
          justify-content:center;height:100vh;margin:0;
          font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;}</style>
        </head><body><p>⏳ $msg</p></body></html>
    """.trimIndent()

    private fun errorHtml(msg: String) = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{background:#2b2b2b;color:#ff6b6b;padding:16px;
          font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;}</style>
        </head><body><p>${msg.replace("<", "&lt;").replace(">", "&gt;")}</p></body></html>
    """.trimIndent()
}
