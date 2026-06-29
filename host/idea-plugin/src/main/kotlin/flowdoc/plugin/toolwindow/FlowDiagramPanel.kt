package flowdoc.plugin.toolwindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import flowdoc.core.model.DiagramFormat
import flowdoc.core.model.DiagramOutput
import flowdoc.core.model.DiagramType
import flowdoc.core.model.RenderedDiagram
import flowdoc.core.model.SourceLocation
import flowdoc.plugin.services.FlowIndexListener
import flowdoc.plugin.services.FlowIndexNotifier
import flowdoc.plugin.services.FlowProjectService
import flowdoc.plugin.util.FlowDocLogger
import flowdoc.plugin.viewer.DiagramViewerProvider
import flowdoc.plugin.viewer.MermaidViewerProvider
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu

private val log = FlowDocLogger.getLogger("idea/FlowDiagramPanel")

/**
 * FlowDoc Tool Window 主面板。
 *
 * 布局：
 * ┌──────────────────────────────────────────────────────┐
 * │  [图表类型 ▼]  [深度 ▼]  [刷新]  [导出 ▼]   flowId  │  ← 工具栏
 * ├──────────────────────────────────────────────────────┤
 * │                                                      │
 * │              JCEF Mermaid 渲染区域                    │
 * │                                                      │
 * └──────────────────────────────────────────────────────┘
 *
 * - [showDiagram] 由 Gutter 图标点击或外部调用驱动
 * - 订阅 [FlowIndexNotifier]，索引更新后自动刷新当前图表
 * - 图节点点击通过 [JBCefJSQuery] 桥接，跳转到对应源码行
 * - 导出 SVG：通过 JS 获取 SVG outerHTML 后写入文件；导出 PNG：Robot 截图
 */
class FlowDiagramPanel(
    private val project: Project,
    private val viewerProvider: DiagramViewerProvider = MermaidViewerProvider
) : JPanel(BorderLayout()) {

    private val browser = JBCefBrowser()
    private val clickQuery:       JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val expandQuery:      JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val contextMenuQuery: JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val svgExportQuery:   JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val pngExportQuery:   JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val viewportQuery:    JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)

    @Volatile
    private var currentFlowId: String? = null
    private var currentDiagram: DiagramOutput? = null
    /**
     * 最近一次的视口状态 "zoom|panX|panY"，由 JS 端 svg-pan-zoom 回调持续上报。
     * 刷新/展开同一流程图时注入回 HTML 以恢复视角，避免每次自动刷新都重置缩放与位置；
     * 切换到不同 flowId 时清空（旧视角不适用于新图）。CEF I/O 线程写、EDT 读，故 @Volatile。
     */
    @Volatile
    private var lastViewport: String? = null
    /** 用户手动展开的子调用 flowId 集合；切换 flowId 时自动清空 */
    private val expandedCallIds: MutableSet<String> = mutableSetOf()
    /**
     * 用户为多实现类节点选定的具体实现：步骤节点 ID → 选中实现类的 flowId。
     * 切换 flowId 时自动清空，保证不同方法间选择互不干扰。
     */
    private val selectedImplForNode: MutableMap<String, String> = mutableMapOf()

    private val typeCombo   = JComboBox(arrayOf("流程图", "时序图", "调用图")).also {
        val pref = it.preferredSize
        it.maximumSize = java.awt.Dimension(pref.width, pref.height)
    }
    private val refreshBtn  = JButton("刷新")
    private val exportBtn   = JButton("导出")
    private val flowIdLabel = JLabel("—")

    init {
        val toolbar = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(typeCombo)
            add(refreshBtn)
            add(exportBtn)
            add(flowIdLabel)
        }
        add(toolbar, BorderLayout.NORTH)
        add(browser.component, BorderLayout.CENTER)

        // JS → Java：节点点击 → 仅跳转源码
        clickQuery.addHandler { nodeId ->
            currentDiagram?.nodeLinks?.get(nodeId)?.let { navigateToSource(it) }
            null
        }

        // JS → Java：展开按钮点击 → 切换展开/折叠状态并刷新图表
        // CEF 回调运行在 CEF I/O 线程，expandedCallIds 和 showDiagram 均需在 EDT 上访问，
        // 通过 invokeLater 将所有状态变更统一派发到 EDT，消除跨线程竞争。
        expandQuery.addHandler { nodeId ->
            val diagram = currentDiagram
            val callId  = diagram?.callNodeExpansionMap?.get(nodeId)
            if (callId != null) {
                ApplicationManager.getApplication().invokeLater {
                    if (callId in expandedCallIds) expandedCallIds.remove(callId) else expandedCallIds.add(callId)
                    log.debug("expandQuery: toggled expansion for callId=$callId, expanded=${callId in expandedCallIds}")
                    currentFlowId?.let { showDiagram(it) }
                }
            }
            null
        }

        // JS → Java：右键菜单动作 + 多实现类选择
        // payload 格式：
        //   nodeId|collapse
        //   nodeId|expand:N
        //   nodeId|selectImpl:flowId            （多实现：选择并展开 1 层）
        //   nodeId|selectImplAndExpand:flowId:N （多实现：选择并展开 N 层）
        // 同 expandQuery，所有状态变更均在 EDT 上执行。
        contextMenuQuery.addHandler { payload ->
            val sep = payload.indexOf('|')
            if (sep >= 0) {
                val nodeId = payload.substring(0, sep)
                val action = payload.substring(sep + 1)
                ApplicationManager.getApplication().invokeLater {
                    when {
                        action == "collapse" -> {
                            expandedCallIds.clear()
                            currentFlowId?.let { showDiagram(it) }
                        }
                        action.startsWith("expand:") -> {
                            val depth = action.substringAfter("expand:").toIntOrNull() ?: 1
                            expandNodeToDepth(nodeId, depth)
                        }
                        action.startsWith("selectImpl:") -> {
                            val chosenFlowId = action.substringAfter("selectImpl:")
                            selectedImplForNode[nodeId] = chosenFlowId
                            expandedCallIds.add(nodeId)
                            currentFlowId?.let { showDiagram(it) }
                        }
                        action.startsWith("selectImplAndExpand:") -> {
                            // 格式：selectImplAndExpand:flowId:depth
                            val body       = action.substringAfter("selectImplAndExpand:")
                            val lastColon  = body.lastIndexOf(':')
                            val chosenFlowId = if (lastColon > 0) body.substring(0, lastColon) else body
                            val depth        = if (lastColon > 0) body.substring(lastColon + 1).toIntOrNull() ?: 1 else 1
                            selectedImplForNode[nodeId] = chosenFlowId
                            expandMultiImplNodeToDepth(nodeId, depth)
                        }
                    }
                }
            }
            null
        }

        // JS → Java：SVG 导出内容回传
        svgExportQuery.addHandler { svgHtml ->
            if (svgHtml.isNotBlank()) {
                ApplicationManager.getApplication().invokeLater {
                    saveSvgToFile(svgHtml)
                }
            }
            null
        }

        // JS → Java：PNG canvas 数据回传（base64 data URL）
        pngExportQuery.addHandler { pngData ->
            when {
                pngData.startsWith("data:image/png;base64,") ->
                    ApplicationManager.getApplication().invokeLater { savePngFromDataUrl(pngData) }
                pngData.startsWith("error:") ->
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, "PNG 图像生成失败，请重试", "FlowDoc")
                    }
            }
            null
        }

        // JS → Java：视口（zoom/pan）变化上报，用于刷新后恢复视角
        viewportQuery.addHandler { payload ->
            if (payload.isNotBlank()) lastViewport = payload
            null
        }

        // 工具栏事件
        typeCombo.addActionListener  { currentFlowId?.let { showDiagram(it) } }
        refreshBtn.addActionListener { currentFlowId?.let { showDiagram(it) } }
        exportBtn.addActionListener  { showExportMenu() }

        project.messageBus.connect().subscribe(FlowIndexNotifier.TOPIC, FlowIndexListener { newProject ->
            // 监听器在发布者线程上调用（通常是 pooled thread），
            // 把判断和刷新统一调度到 EDT，避免线程可见性问题。
            log.info("onIndexRebuilt RECEIVED: ${newProject.index.byFlowId.size} flowId(s), " +
                "currentFlowId=$currentFlowId (will dispatch to EDT)")
            ApplicationManager.getApplication().invokeLater {
                val fid = currentFlowId
                if (fid == null) {
                    log.info("onIndexRebuilt EDT: currentFlowId is null, skipping refresh")
                    return@invokeLater
                }
                if (fid in newProject.index.byFlowIdToUnitId) {
                    log.info("onIndexRebuilt EDT: flowId=$fid in index, calling showDiagram for refresh")
                    showDiagram(fid)
                } else {
                    log.info("onIndexRebuilt EDT: flowId=$fid NOT in index, keeping current diagram")
                }
            }
        })

        log.debug("FlowDiagramPanel: initialized for project='${project.name}'")
        browser.loadHTML(placeholderHtml())
    }

    fun showDiagram(flowId: String) {
        log.info("showDiagram: flowId=$flowId, typeIdx=${typeCombo.selectedIndex}")
        ApplicationManager.getApplication().invokeLater {
            // 切换到新 flowId 时重置手动展开、实现类选择状态，以及视口（旧视角不适用于新图）
            if (flowId != currentFlowId) {
                expandedCallIds.clear()
                selectedImplForNode.clear()
                lastViewport = null
                log.debug("showDiagram: flowId changed, expandedCallIds/selectedImplForNode/lastViewport cleared")
            }
            currentFlowId    = flowId
            flowIdLabel.text = "  $flowId"

            val projectService = FlowProjectService.getInstance(project)
            val flowProject    = projectService.flowProject
            if (flowProject == null) {
                log.warn("showDiagram: index not ready for flowId=$flowId")
                browser.loadHTML(errorHtml("索引尚未就绪，请稍后重试"))
                return@invokeLater
            }

            // 二次防御：showDiagram 可能由刷新按钮或展开操作直接触发，
            // 此时 flowProject 可能已不含该 flowId（如文件刚被删除）。
            // 直接跳过渲染，保持当前画面，避免 getDiagram 返回错误注释送入 Mermaid。
            if (flowId !in flowProject.index.byFlowIdToUnitId) {
                log.warn("showDiagram: flowId=$flowId not in index, skipping render")
                return@invokeLater
            }

            val diagramType = currentDiagramType()
            log.debug("showDiagram: diagramType=$diagramType")

            runCatching {
                val start   = System.currentTimeMillis()
                val diagram = projectService.service.getDiagram(
                    flowId, diagramType, DiagramFormat.MERMAID, 0, flowProject,
                    expandedCallIds.toSet(), selectedImplForNode.toMap()
                )
                currentDiagram = diagram
                log.info("showDiagram: rendering ${diagram.content.length} chars in browser (${diagram.format}), " +
                    "${System.currentTimeMillis() - start}ms | flowId=$flowId, " +
                    "expandedCallIds=${expandedCallIds.size}, collapsedCallNodes=${diagram.callNodeExpansionMap.size}")
                browser.loadHTML(buildDiagramHtml(diagram))
            }.onFailure { e ->
                log.error("showDiagram: getDiagram failed for flowId=$flowId", e)
                browser.loadHTML(errorHtml("渲染失败：${e.message}"))
            }
        }
    }

    // ── 导出 ─────────────────────────────────────────────────────────────────

    private fun showExportMenu() {
        if (currentDiagram == null) {
            Messages.showWarningDialog(project, "尚无可导出的图表，请先打开一个流程图", "FlowDoc")
            return
        }
        val menu = JPopupMenu()
        menu.add("导出 SVG...").addActionListener { triggerSvgExport() }
        menu.add("导出 PNG...").addActionListener { exportPng() }
        menu.show(exportBtn, 0, exportBtn.height)
    }

    private fun triggerSvgExport() {
        // 通知 JS 取 SVG 内容，结果通过 svgExportQuery 回调传回 Java
        browser.cefBrowser.executeJavaScript(
            "window.flowdocExportSvg && window.flowdocExportSvg()", "", 0
        )
    }

    private fun saveSvgToFile(svgHtml: String) {
        runCatching {
            val desc    = FileSaverDescriptor("导出 SVG", "选择保存路径", "svg")
            val dialog  = FileChooserFactory.getInstance().createSaveFileDialog(desc, project)
            val wrapper = dialog.save(null as com.intellij.openapi.vfs.VirtualFile?, safeName("svg")) ?: return
            wrapper.file.writeText("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n$svgHtml",
                Charsets.UTF_8)
            log.info("saveSvgToFile: saved ${wrapper.file.absolutePath}")
        }.onFailure { e ->
            log.error("saveSvgToFile failed", e)
            Messages.showErrorDialog(project, "导出 SVG 失败：${e.message}", "FlowDoc")
        }
    }

    private fun exportPng() {
        if (currentDiagram == null) {
            Messages.showWarningDialog(project, "尚无可导出的图表，请先打开一个流程图", "FlowDoc")
            return
        }
        // invokeLater 推迟到当前 EDT 事件（JPopupMenu 关闭动作）处理完毕后再执行，
        // 确保 Swing 弹窗已从屏幕移除，不会被截入画面
        javax.swing.SwingUtilities.invokeLater {
            browser.cefBrowser.executeJavaScript(
                "window.flowdocExportPng && window.flowdocExportPng()", "", 0
            )
        }
    }

    private fun savePngFromDataUrl(dataUrl: String) {
        runCatching {
            val base64 = dataUrl.substringAfter("base64,")
            val bytes  = java.util.Base64.getDecoder().decode(base64)
            val desc   = FileSaverDescriptor("导出 PNG", "选择保存路径", "png")
            val dialog = FileChooserFactory.getInstance().createSaveFileDialog(desc, project)
            val wrapper = dialog.save(null as com.intellij.openapi.vfs.VirtualFile?, safeName("png")) ?: return
            wrapper.file.writeBytes(bytes)
            log.info("savePngFromDataUrl: saved ${wrapper.file.absolutePath}")
        }.onFailure { e ->
            log.error("savePngFromDataUrl failed", e)
            Messages.showErrorDialog(project, "导出 PNG 失败：${e.message}", "FlowDoc")
        }
    }

    private fun safeName(ext: String) =
        "flowdoc-${(currentFlowId ?: "diagram").replace(".", "-")}.$ext"

    private fun escapeJs(s: String) =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    // ── 展开/折叠辅助 ──────────────────────────────────────────────────────────

    private fun currentDiagramType() = when (typeCombo.selectedIndex) {
        1    -> DiagramType.SEQUENCE
        2    -> DiagramType.CALL_GRAPH
        else -> DiagramType.FLOWCHART
    }

    /**
     * 将 [nodeId] 对应的子流程展开到 [requestedDepth] 层（必须在 EDT 上调用）。
     *
     * 算法（迭代式 BFS 渲染）：
     * 1. 将 [nodeId] 对应的 callId 加入 [expandedCallIds]（第 1 层）
     * 2. 用当前 expandedCallIds 重新调用 getDiagram，得到新的 callNodeExpansionMap
     * 3. 从 callNodeExpansionMap 中找出所有尚未展开的 callId（新增叶子），加入 expandedCallIds（第 N 层）
     * 4. 重复步骤 2-3，直到达到 requestedDepth 或没有新节点可展开
     * 5. 调用 showDiagram 使最终 expandedCallIds 生效
     *
     * 注意：getDiagram 是无副作用的纯计算调用，只用于推导每层新增叶子，不直接渲染浏览器。
     */
    private fun expandNodeToDepth(nodeId: String, requestedDepth: Int) {
        val initialCallId = currentDiagram?.callNodeExpansionMap?.get(nodeId) ?: return
        val flowId        = currentFlowId ?: return
        ApplicationManager.getApplication().invokeLater {
            val ps          = FlowProjectService.getInstance(project)
            val flowProject = ps.flowProject ?: run { showDiagram(flowId); return@invokeLater }

            expandedCallIds.add(initialCallId)

            if (requestedDepth > 1) {
                var known = expandedCallIds.toSet()
                for (level in 2..requestedDepth) {
                    val temp = runCatching {
                        ps.service.getDiagram(
                            flowId, currentDiagramType(), DiagramFormat.MERMAID, 0,
                            flowProject, known, selectedImplForNode.toMap()
                        )
                    }.getOrNull() ?: break
                    val next = temp.callNodeExpansionMap.values.filter { it !in known }
                    if (next.isEmpty()) break
                    expandedCallIds.addAll(next)
                    known = expandedCallIds.toSet()
                }
            }
            showDiagram(flowId)
        }
    }

    /**
     * 为多实现类节点选定实现后，展开到指定深度。
     *
     * 流程：
     * 1. [selectedImplForNode] 已由调用方设置（nodeId → chosenFlowId）
     * 2. 不把 nodeId 加入 [expandedCallIds]，先渲染一次得到"单实现折叠"状态的图
     * 3. 此时 [DiagramOutput.callNodeExpansionMap] 含有 nodeId（单实现已解析）
     * 4. 用该 callId 调用普通展开逻辑，展开至 [requestedDepth] 层
     */
    private fun expandMultiImplNodeToDepth(nodeId: String, requestedDepth: Int) {
        val flowId = currentFlowId ?: return
        val ps     = FlowProjectService.getInstance(project)
        val fp     = ps.flowProject ?: run { showDiagram(flowId); return }

        // 先不展开，获取以单实现渲染的新图（impl 已解析，node 出现在 callNodeExpansionMap）
        val freshDiagram = runCatching {
            ps.service.getDiagram(
                flowId, currentDiagramType(), DiagramFormat.MERMAID, 0,
                fp, expandedCallIds.toSet(), selectedImplForNode.toMap()
            )
        }.getOrNull() ?: run { showDiagram(flowId); return }

        val initialCallId = freshDiagram.callNodeExpansionMap[nodeId]
            ?: run { showDiagram(flowId); return }

        // 更新 currentDiagram 以便后续 expandNodeToDepth 能从中读取
        currentDiagram = freshDiagram
        expandedCallIds.add(initialCallId)

        if (requestedDepth > 1) {
            var known = expandedCallIds.toSet()
            for (level in 2..requestedDepth) {
                val temp = runCatching {
                    ps.service.getDiagram(
                        flowId, currentDiagramType(), DiagramFormat.MERMAID, 0,
                        fp, known, selectedImplForNode.toMap()
                    )
                }.getOrNull() ?: break
                val next = temp.callNodeExpansionMap.values.filter { it !in known }
                if (next.isEmpty()) break
                expandedCallIds.addAll(next)
                known = expandedCallIds.toSet()
            }
        }
        showDiagram(flowId)
    }

    // ── 源码跳转 ──────────────────────────────────────────────────────────────

    private fun navigateToSource(loc: SourceLocation) {
        ApplicationManager.getApplication().invokeLater {
            VirtualFileManager.getInstance().findFileByNioPath(loc.file)?.let { vFile ->
                OpenFileDescriptor(project, vFile, loc.startLine - 1, 0).navigate(true)
            }
        }
    }

    // ── HTML 模板 ─────────────────────────────────────────────────────────────

    private fun buildDiagramHtml(output: DiagramOutput): String {
        val clickBridge      = clickQuery.inject("nodeId", "function(r){}", "function(e){}")
        val expandBridge     = expandQuery.inject("nodeId", "function(r){}", "function(e){}")
        val contextBridge    = contextMenuQuery.inject("payload", "function(r){}", "function(e){}")
        val svgExportBridge  = svgExportQuery.inject(
            "svgContent", "function(r){}", "function(e){console.error('SVG export error',e)}"
        )
        val pngExportBridge  = pngExportQuery.inject(
            "pngData", "function(r){}", "function(e){console.error('PNG export error',e)}"
        )
        val viewportBridge   = viewportQuery.inject("vp", "function(r){}", "function(e){}")

        // 注入待恢复的初始视口；同一流程图刷新/展开时为上次视角，否则为 null（用默认 fit/center）
        val initialViewportJs = lastViewport
            ?.split("|")
            ?.takeIf { it.size == 3 }
            ?.let { (z, x, y) ->
                val zoom = z.toDoubleOrNull(); val px = x.toDoubleOrNull(); val py = y.toDoubleOrNull()
                if (zoom != null && px != null && py != null) "{zoom:$zoom,x:$px,y:$py}" else "null"
            } ?: "null"

        // 序列化可展开节点状态：nodeId -> true(已展开) | false(已折叠)；undefined 表示不可展开
        val expandableJs = buildString {
            append("var _fdExpandable={")
            output.callNodeExpansionMap.entries.joinTo(this, ",") { (nodeId, callId) ->
                "\"$nodeId\":${callId in expandedCallIds}"
            }
            append("};")
        }

        // 序列化多实现类候选：nodeId -> [{n:"ClassName#method",f:"flowId"}, ...]
        val multiImplJs = buildString {
            append("var _fdMultiImpl={")
            output.multiImplExpansionMap.entries.joinTo(this, ",") { (nodeId, opts) ->
                val optsJson = opts.joinToString(",") { opt ->
                    "{n:\"${escapeJs(opt.displayName)}\",f:\"${escapeJs(opt.flowId)}\"}"
                }
                "\"$nodeId\":[$optsJson]"
            }
            append("};")
        }

        val onNodeReadyJs = """
            if (svgEl) {
                $expandableJs
                $multiImplJs
                var SVG_NS = 'http://www.w3.org/2000/svg';

                // ── 右键上下文菜单 ────────────────────────────────────────────
                var ctxEl = document.createElement('div');
                ctxEl.id = 'fd-ctx';
                function _fdMakeItem(label, action) {
                    var el = document.createElement('div');
                    el.className = 'fd-ctx-item';
                    el.textContent = label;
                    el.addEventListener('click', function(e) {
                        e.stopPropagation();
                        ctxEl.style.display = 'none';
                        var nid = window._fdCtxNodeId || '';
                        var multiImpls = _fdMultiImpl[nid];
                        // 多实现节点 + 右键展开：先弹实现类选择器，再按深度展开
                        if (multiImpls && multiImpls.length > 0 && action.indexOf('expand:') === 0) {
                            var depth = parseInt(action.split(':')[1] || '1');
                            _fdShowImplChooser(nid, multiImpls, depth, true, window._fdLastCtxX, window._fdLastCtxY);
                        } else {
                            var payload = nid + '|' + action;
                            $contextBridge
                        }
                    });
                    return el;
                }
                function _fdMakeSep() {
                    var el = document.createElement('div');
                    el.className = 'fd-ctx-sep';
                    return el;
                }
                // "重新选择实现"项：仅多实现节点（含已选定的）可见，点击重新弹出实现类选择器，
                // 应对误选、配置变更后想切换到另一个实现的场景。在 contextmenu 时按节点动态显隐。
                var _fdReselectItem = document.createElement('div');
                _fdReselectItem.className = 'fd-ctx-item';
                _fdReselectItem.textContent = '重新选择实现';
                _fdReselectItem.addEventListener('click', function(e) {
                    e.stopPropagation();
                    ctxEl.style.display = 'none';
                    var nid = window._fdCtxNodeId || '';
                    var impls = _fdMultiImpl[nid];
                    if (impls && impls.length > 0) {
                        _fdShowImplChooser(nid, impls, 1, false, window._fdLastCtxX, window._fdLastCtxY);
                    }
                });
                var _fdReselectSep = _fdMakeSep();
                ctxEl.appendChild(_fdReselectItem);
                ctxEl.appendChild(_fdReselectSep);
                ctxEl.appendChild(_fdMakeItem('折叠全部',  'collapse'));
                ctxEl.appendChild(_fdMakeSep());
                ctxEl.appendChild(_fdMakeItem('展开 1 层', 'expand:1'));
                ctxEl.appendChild(_fdMakeItem('展开 2 层', 'expand:2'));
                ctxEl.appendChild(_fdMakeItem('展开 3 层', 'expand:3'));
                ctxEl.appendChild(_fdMakeItem('展开 4 层', 'expand:4'));
                document.body.appendChild(ctxEl);

                // ── 实现类选择器弹窗 ──────────────────────────────────────────
                var implEl = document.createElement('div');
                implEl.id = 'fd-impl';
                document.body.appendChild(implEl);

                /**
                 * 显示实现类选择器。
                 * @param nid       步骤节点 ID
                 * @param impls     实现类选项数组 [{n: displayName, f: flowId}, ...]
                 * @param depth     展开层数（isCtx=true 时传递给 selectImplAndExpand）
                 * @param isCtx     true = 右键"展开 N 层"触发（depth 有意义）；false = 直接展开 1 层
                 * @param x, y      弹窗定位坐标
                 */
                function _fdShowImplChooser(nid, impls, depth, isCtx, x, y) {
                    implEl.innerHTML = '';
                    var header = document.createElement('div');
                    header.className = 'fd-impl-hdr';
                    header.textContent = '选择实现类';
                    implEl.appendChild(header);
                    impls.forEach(function(impl) {
                        var item = document.createElement('div');
                        item.className = 'fd-impl-item';
                        item.textContent = impl.n;
                        item.addEventListener('click', function(e) {
                            e.stopPropagation();
                            implEl.style.display = 'none';
                            var action = isCtx
                                ? 'selectImplAndExpand:' + impl.f + ':' + depth
                                : 'selectImpl:' + impl.f;
                            var payload = nid + '|' + action;
                            $contextBridge
                        });
                        implEl.appendChild(item);
                    });
                    var px = Math.min(x || 80, window.innerWidth  - 180);
                    var py = Math.min(y || 80, window.innerHeight - 40 - impls.length * 32);
                    implEl.style.left    = px + 'px';
                    implEl.style.top     = py + 'px';
                    implEl.style.display = 'block';
                }

                // 点击任意位置 / 右键其他区域 → 关闭菜单和选择器
                document.addEventListener('click',       function() { ctxEl.style.display='none'; implEl.style.display='none'; });
                document.addEventListener('contextmenu', function() { ctxEl.style.display='none'; implEl.style.display='none'; });

                // ── 节点事件绑定 ─────────────────────────────────────────────
                svgEl.querySelectorAll('g.node[id]').forEach(function(node) {
                    var m = node.id.match(/^flowchart-(.+)-\d+${'$'}/);
                    if (!m) return;
                    var flowNodeId = m[1];
                    node.style.cursor = 'pointer';
                    var expandState  = _fdExpandable[flowNodeId];
                    var multiImpls   = _fdMultiImpl[flowNodeId];

                    if (expandState !== undefined || multiImpls !== undefined) {
                        // ── 圆形按钮（蓝色 +/- 或紫色 ?） ────────────────────
                        try {
                            var bbox  = node.getBBox();
                            var cx    = bbox.x + bbox.width;
                            var cy    = bbox.y;
                            var isMulti = multiImpls !== undefined && expandState === undefined;
                            var fillClr  = isMulti ? '#7b4ae2' : '#3a78f2';
                            var hoverClr = isMulti ? '#9966ff' : '#5a90ff';
                            var symbol   = isMulti ? '?' : (expandState ? '−' : '+');
                            var btnG = document.createElementNS(SVG_NS, 'g');
                            btnG.style.cursor = 'pointer';
                            var bg = document.createElementNS(SVG_NS, 'circle');
                            bg.setAttribute('cx', cx); bg.setAttribute('cy', cy);
                            bg.setAttribute('r', '9');
                            bg.setAttribute('fill', fillClr);
                            bg.setAttribute('stroke', '#1e1f2b');
                            bg.setAttribute('stroke-width', '1.5');
                            bg.addEventListener('mouseenter', function() { bg.setAttribute('fill', hoverClr); });
                            bg.addEventListener('mouseleave', function() { bg.setAttribute('fill', fillClr); });
                            var txt = document.createElementNS(SVG_NS, 'text');
                            txt.setAttribute('x', cx); txt.setAttribute('y', cy + 4);
                            txt.setAttribute('text-anchor', 'middle');
                            txt.setAttribute('fill', '#fff');
                            txt.setAttribute('font-size', '12');
                            txt.setAttribute('font-weight', 'bold');
                            txt.setAttribute('pointer-events', 'none');
                            txt.textContent = symbol;
                            btnG.appendChild(bg); btnG.appendChild(txt);
                            node.appendChild(btnG);
                            btnG.addEventListener('click', function(e) {
                                e.stopPropagation();
                                if (window._fdDragMoved) return;
                                if (isMulti) {
                                    // 紫色 ? 按钮：弹出实现类选择器（深度 1，非右键模式）
                                    var svgRect = svgEl.getBoundingClientRect();
                                    _fdShowImplChooser(flowNodeId, multiImpls, 1, false,
                                        e.clientX, e.clientY);
                                } else {
                                    var nodeId = flowNodeId;
                                    $expandBridge
                                }
                            });
                        } catch(err) {}

                        // ── 右键菜单 ──────────────────────────────────────────
                        node.addEventListener('contextmenu', function(e) {
                            e.preventDefault();
                            e.stopPropagation();
                            implEl.style.display = 'none';
                            window._fdCtxNodeId  = flowNodeId;
                            window._fdLastCtxX   = e.clientX;
                            window._fdLastCtxY   = e.clientY;
                            // "重新选择实现"仅多实现节点（含已选定的）可见
                            var canReselect = _fdMultiImpl[flowNodeId] !== undefined;
                            _fdReselectItem.style.display = canReselect ? 'block' : 'none';
                            _fdReselectSep.style.display  = canReselect ? 'block' : 'none';
                            var mw = 145, mh = canReselect ? 215 : 175;
                            ctxEl.style.left    = Math.min(e.clientX, window.innerWidth  - mw - 5) + 'px';
                            ctxEl.style.top     = Math.min(e.clientY, window.innerHeight - mh - 5) + 'px';
                            ctxEl.style.display = 'block';
                        });
                    }

                    // ── 左键：跳转源码 ────────────────────────────────────────
                    node.addEventListener('click', function(e) {
                        if (window._fdDragMoved) return;
                        var nodeId = flowNodeId;
                        $clickBridge
                    });
                });
            }
        """.trimIndent()

        val extraJs = """
            /* ── 导出辅助：重新渲染得到未经 svg-pan-zoom 变换的原始 SVG ──
               不直接操作当前 DOM（svg-pan-zoom 已修改 viewBox / transform），
               而是用保存的 Mermaid 源码重新 render，得到干净的原始 SVG。 ── */
            function _fdFreshRender(callback) {
                var code = window._fdCurrentMermaidCode;
                if (!code) { callback(null); return; }
                mermaid.render('fd-ex-' + Date.now(), code).then(function(res) {
                    var tmp = document.createElement('div');
                    tmp.innerHTML = res.svg || res;
                    callback(tmp.querySelector('svg'));
                }).catch(function() { callback(null); });
            }
            function _fdSvgSize(svgEl) {
                var vb = svgEl.getAttribute('viewBox') || '0 0 800 600';
                var pts = vb.trim().split(/[\s,]+/);
                return {
                    vw: pts.length >= 3 ? Math.round(parseFloat(pts[2])) : 800,
                    vh: pts.length >= 4 ? Math.round(parseFloat(pts[3])) : 600
                };
            }
            /* ── SVG 导出 ── */
            window.flowdocExportSvg = function() {
                _fdFreshRender(function(svgEl) {
                    if (!svgEl) { var svgContent = ''; $svgExportBridge; return; }
                    var sz = _fdSvgSize(svgEl);
                    svgEl.removeAttribute('style');
                    svgEl.setAttribute('xmlns',  'http://www.w3.org/2000/svg');
                    svgEl.setAttribute('width',  sz.vw);
                    svgEl.setAttribute('height', sz.vh);
                    var svgContent = svgEl.outerHTML;
                    $svgExportBridge
                });
            };
            /* ── PNG 导出：
               Mermaid 使用 htmlLabels:true，SVG 中含 <foreignObject>。
               浏览器安全策略：含 <foreignObject> 的 SVG 作为 <img> src 时会污染
               canvas（taint），导致 toDataURL 抛出 SecurityError。
               解决：导出前将所有 <foreignObject> 替换为等价的 SVG <text>，
               再用 encodeURIComponent data-URL（而非 blob URL）加载，避免跨域限制。 ── */
            window.flowdocExportPng = function() {
                /* 隐藏浏览器内非图形覆盖层（操作按钮、提示文字等） */
                var _overlayIds = ['ctrl', 'hint', 'err'];
                var _saved = _overlayIds.map(function(id) {
                    var el = document.getElementById(id);
                    var prev = el ? el.style.visibility : null;
                    if (el) el.style.visibility = 'hidden';
                    return { el: el, vis: prev };
                });
                function _restore() {
                    _saved.forEach(function(s) { if (s.el) s.el.style.visibility = s.vis; });
                }
                _fdFreshRender(function(svgEl) {
                    if (!svgEl) {
                        _restore();
                        var pngData = 'error:no_svg';
                        $pngExportBridge
                        return;
                    }
                    var sz = _fdSvgSize(svgEl);
                    var vw = sz.vw, vh = sz.vh;
                    svgEl.removeAttribute('style');
                    svgEl.setAttribute('xmlns',  'http://www.w3.org/2000/svg');
                    svgEl.setAttribute('width',  vw);
                    svgEl.setAttribute('height', vh);
                    /* 替换 <foreignObject> 为 SVG <text> */
                    var ns = 'http://www.w3.org/2000/svg';
                    svgEl.querySelectorAll('foreignObject').forEach(function(fo) {
                        var txt = fo.textContent.trim();
                        var x = parseFloat(fo.getAttribute('x') || '0');
                        var y = parseFloat(fo.getAttribute('y') || '0');
                        var w = parseFloat(fo.getAttribute('width')  || '100');
                        var h = parseFloat(fo.getAttribute('height') || '20');
                        var t = document.createElementNS(ns, 'text');
                        t.setAttribute('x', x + w / 2);
                        t.setAttribute('y', y + h / 2 + 5);
                        t.setAttribute('text-anchor', 'middle');
                        t.setAttribute('fill', '#d4d8e8');
                        t.setAttribute('font-size', '13');
                        t.setAttribute('font-family', 'sans-serif');
                        t.textContent = txt;
                        fo.parentNode.replaceChild(t, fo);
                    });
                    var svgStr = new XMLSerializer().serializeToString(svgEl);
                    /* encodeURIComponent data URL 不受 blob 跨域限制 */
                    var src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svgStr);
                    var img = new Image();
                    img.onload = function() {
                        var s = 2;
                        var cv = document.createElement('canvas');
                        cv.width  = Math.round(vw * s);
                        cv.height = Math.round(vh * s);
                        var ctx = cv.getContext('2d');
                        ctx.scale(s, s);
                        ctx.fillStyle = '#1e1f2b';
                        ctx.fillRect(0, 0, vw, vh);
                        try {
                            ctx.drawImage(img, 0, 0, vw, vh);
                            var pngData = cv.toDataURL('image/png');
                            _restore();
                            $pngExportBridge
                        } catch(e) {
                            _restore();
                            var pngData = 'error:canvas_' + e.message;
                            $pngExportBridge
                        }
                    };
                    img.onerror = function() {
                        _restore();
                        var pngData = 'error:img_load';
                        $pngExportBridge
                    };
                    img.src = src;
                });
            };

            /* ── 视角保持：同一流程图刷新/展开时保留 zoom/pan，避免视角重置 ──
               svg-pan-zoom 初始化在 IIFE 内异步完成，故轮询等待 window._panZoom 就绪，
               先恢复 Java 注入的上次视角，再注册 onZoom/onPan 回调持续上报当前视角。 ── */
            (function _fdViewportKeeper() {
                function whenReady(cb) {
                    if (window._panZoom) cb(window._panZoom);
                    else setTimeout(function() { whenReady(cb); }, 30);
                }
                whenReady(function(pz) {
                    var initView = $initialViewportJs;
                    if (initView) {
                        try { pz.zoom(initView.zoom); pz.pan({x: initView.x, y: initView.y}); } catch(e) {}
                    }
                    var _vpTimer = null;
                    function reportView() {
                        if (_vpTimer) clearTimeout(_vpTimer);
                        _vpTimer = setTimeout(function() {
                            try {
                                var p  = pz.getPan();
                                var vp = pz.getZoom() + '|' + p.x + '|' + p.y;
                                $viewportBridge
                            } catch(e) {}
                        }, 80);
                    }
                    if (pz.setOnZoom) pz.setOnZoom(function() { reportView(); });
                    if (pz.setOnPan)  pz.setOnPan(function() { reportView(); });
                });
            })();
        """.trimIndent()

        return viewerProvider.buildHtml(output.toRenderedDiagram(), onNodeReadyJs, extraJs)
    }

    private fun placeholderHtml() = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{background:#2b2b2b;color:#6c7178;display:flex;align-items:center;
          justify-content:center;height:100vh;margin:0;
          font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;}</style>
        </head><body><p>点击含 @flow 注解的方法旁 Gutter 图标，或调用 FlowDoc 动作查看流程图</p></body></html>
    """.trimIndent()

    private fun errorHtml(msg: String) = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{background:#2b2b2b;color:#ff6b6b;padding:16px;
          font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;}</style>
        </head><body><p>${msg.replace("<", "&lt;").replace(">", "&gt;")}</p></body></html>
    """.trimIndent()
}
