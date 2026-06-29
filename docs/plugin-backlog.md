# FlowDoc IDEA Plugin — 功能 Backlog

## MVP（v1，已实现）

| 功能 | FlowService 方法 | IDE 形态 |
|---|---|---|
| 项目索引 | `parseProject` / `onFileChanged` | 项目启动时全量构建，文件保存时增量更新 |
| 流程图预览 | `getDiagram` | 右侧 Tool Window，JCEF 渲染 Mermaid |
| 悬停 Tooltip | `searchByLocation` | Hover 文档，展示 @flow 注解详情 |
| 规则检查 | `checkRules` | LocalInspection，红/黄波浪线 |
| Gutter 图标 | `searchByLocation` | 方法旁点击图标跳转 Tool Window |

---

## 待实现功能（按优先级排序）

### P1 — 核心交互

#### 1. 注解关键词搜索
- **FlowService 方法**：`searchByKeyword`
- **IDE 形态**：`Find Action`（Ctrl+Shift+A）注册 `Search FlowDoc Annotations` 动作，
  弹出可搜索的 `ChooseByNamePopup` 展示匹配注解列表，选中后跳转到对应方法
- **实现要点**：扩展 `GotoSymbolContributor` 或独立弹窗

#### 2. Kotlin 语言支持
- **当前限制**：MVP 的 Inspection / Gutter 仅注册了 `language="JAVA"`
- **扩展方式**：为 `language="kotlin"` 分别注册 `LocalInspectionTool` 和 `LineMarkerProvider`；
  需要在 `plugin.xml` 中 `<depends>org.jetbrains.kotlin</depends>`
- **实现要点**：IDEA Kotlin PSI 的 `KtNamedFunction` 对应 Java 的 `PsiMethod`

#### 3. 图→代码节点跳转 ✅ 已实现
- **实现方式**：`JBCefJSQuery` 桥接；JS 端用 `g.node[id]` 选择器 + 正则 `/^flowchart-(.+)-\d+$/` 提取节点 key，点击后调用 `OpenFileDescriptor` 跳转
- **修复了两个 Bug**：Mermaid v10 节点 ID 前缀为 `flowchart-` 而非 `fd-`；`nodeId` 变量需在 click 回调内用 `const` 声明才能被 `$clickBridge` 捕获

---

### P2 — LLM 辅助功能（需要 API Key 配置）

#### 4. 漂移检测（Drift Detection）✅ 已实现
- **实现文件**：`FlowDriftAction.kt`
- **FlowService 方法**：`detectDrift`
- **IDE 形态**：有 `@flow` 注解的方法右键菜单 → `FlowDoc → 检测注解漂移`；`DriftReportDialog` 展示漂移分数和字段差异，可一键应用 LLM 建议
- **备注**：apply 时保留 `@flow.call`（开发者手动声明的依赖，LLM 无法感知）

#### 5. 注解起草（Draft Annotation）✅ 已实现
- **实现文件**：`FlowDraftAction.kt`
- **FlowService 方法**：`draftAnnotation` / `writeAnnotation`（新增）
- **IDE 形态**：无 `@flow` 注解的方法右键菜单 → `FlowDoc → AI 起草注解`；`DraftPreviewDialog` 展示生成的 Javadoc，确认后写回源文件

#### 6. 注解写回（Write-Back）✅ 已实现
- **实现文件**：`FlowWriteBackService.kt`
- **FlowService 方法**：`updateAnnotation` / `writeAnnotation`（新增）
- **实现要点**：`EditOp` → `Document.replaceString`，在 `WriteCommandAction` 内按行号倒序执行，支持 Undo

---

---

### P2.5 — 代码结构可视化（基于 PSI 源码分析）

#### 11. 代码结构图 Tool Window ✅ 已实现
- **实现文件**：`PsiCodeGraphBuilder.kt` / `CodeGraphService.kt` / `CodeGraphPanel.kt`；core 层新增 `CodeGraph.kt` / `CodeGraphRenderer.kt`
- **功能**：Tool Window 新增"代码结构"标签页，通过 IntelliJ PSI 解析源码，生成**类继承图 / 调用图 / 包结构图**，与 `@flow` 注解无关
- **范围选择**：当前文件 / 当前包 / 整个项目 三种范围，用 JComboBox 切换
- **图表类型**：类继承（CLASS_HIERARCHY）/ 调用图（CALL_GRAPH）/ 包结构（PACKAGE_MAP）
- **节点跳转**：点击叶节点（方法/字段）跳转源码，通过第一个 `JBCefJSQuery` 桥接
- **钻取导航**：点击类节点展开/折叠成员子图；点击包节点切换到该包的类继承视图；工具栏"< 后退"弹回历史（第二个 `JBCefJSQuery` 桥接）
- **@flow 注解叠加**：有注解的节点在 `PsiCodeGraphBuilder` 中通过 `CodeGraphService.getAnnotationMap()` 注入，Renderer 以金色（`annotated` classDef）高亮并附摘要
- **后台构建**：所有 PSI 分析在 `ReadAction.compute` + `executeOnPooledThread` 中异步执行，不阻塞 EDT
- **模型层**：`CodeGraph`（节点/边不可变快照）、`CodeGraphRenderer`（三种图类型的 Mermaid graph TD 输出，含 `mermaidToGraphId` 反查映射）

---

### P3 — 配置与体验完善

#### 7. 插件 Settings 页 ✅ 已实现（完整版）
- **实现文件**：`FlowDocSettings.kt` / `FlowDocSettingsConfigurable.kt`
- **配置项**：LLM（API Key / Base URL / 模型 ID）+ 规则（maxSteps / maxSummaryLength / minCoveragePercent / 仅检查 public 方法）
- **说明**：Inspection 在每次检查时从 `FlowDocSettings` 读取最新配置，无需重启

#### 8. 图表类型与深度控制 ✅ 已实现
- **实现方式**：Tool Window 工具栏有"流程图 / 时序图 / 调用图"和"深度 0-3"两个 JComboBox，切换后自动重渲染

#### 9. Live Template（代码模板）✅ 已实现
- **实现文件**：`resources/liveTemplates/FlowDoc.xml`，注册于 `plugin.xml`
- **模板**：`flow`（方法前输入，生成完整 `/** */` 骨架）、`flowid`（Javadoc 内输入，插入 id+summary 行）

#### 10. 导出图表 ✅ 已实现
- **实现方式**：工具栏"导出"按钮 → 弹出菜单选 SVG 或 PNG
- **SVG**：JS 获取 `svg.outerHTML`，通过 `JBCefJSQuery` 回传 Java 后写入文件
- **PNG**：`java.awt.Robot.createScreenCapture` 截取 JCEF 组件屏幕区域

---

## 参考实现路径

| 功能 | 对应代码位置 |
|---|---|
| `FlowProjectService` | `host/idea-plugin/.../services/FlowProjectService.kt` |
| `FlowFileChangeListener` | `host/idea-plugin/.../listeners/FlowFileChangeListener.kt` |
| `FlowAnnotationInspection` | `host/idea-plugin/.../inspections/FlowAnnotationInspection.kt` |
| `FlowDocumentationProvider` | `host/idea-plugin/.../documentation/FlowDocumentationProvider.kt` |
| `FlowGutterIconProvider` | `host/idea-plugin/.../gutter/FlowGutterIconProvider.kt` |
| `FlowToolWindowFactory` | `host/idea-plugin/.../toolwindow/FlowToolWindowFactory.kt` |
| `FlowDiagramPanel` | `host/idea-plugin/.../toolwindow/FlowDiagramPanel.kt` |
| `CodeGraphPanel` | `host/idea-plugin/.../toolwindow/CodeGraphPanel.kt` |
| `CodeGraphService` | `host/idea-plugin/.../codeview/CodeGraphService.kt` |
| `PsiCodeGraphBuilder` | `host/idea-plugin/.../codeview/PsiCodeGraphBuilder.kt` |
| `CodeGraph` / `CodeGraphRenderer` | `core/.../model/CodeGraph.kt` / `core/.../render/CodeGraphRenderer.kt` |
