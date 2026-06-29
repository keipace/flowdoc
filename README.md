# FlowDoc

> 代码语义注解 · 流程图可视化 · 规约检查 · LLM 辅助

FlowDoc 通过在源码注释中嵌入结构化的 `@flow.*` 注解，自动提取业务流程、生成 Mermaid 图表、执行规约检查，并借助 LLM 完成注解起草与漂移检测。

| 项目 | 信息 |
|---|---|
| 当前版本 | 0.1.0 |
| 语言运行时 | JDK 21+（Gradle Toolchain 自动下载） |
| 构建工具 | Gradle 8.7（含 Wrapper，无需手动安装） |
| 已支持语言 | Java（Kotlin 规划中） |
| 已实现宿主 | CLI（命令行）、IntelliJ IDEA 插件 |
| 已实现图表格式 | Mermaid |
| 已支持 LLM | OpenAI（含兼容接口）、Anthropic Claude、DeepSeek、通义千问 |

---

## 目录

1. [项目结构](#1-项目结构)
2. [构建与安装](#2-构建与安装)
3. [使用指南](#3-使用指南)
4. [注解语法与规约](#4-注解语法与规约)
5. [常见问题](#5-常见问题)

---

## 1. 项目结构

### 1.1 模块概览

项目采用三层可扩展架构——**语言层（lang）**、**应用层（app）**、**宿主层（host）**——各层通过 SPI 接口解耦，可按需独立扩展。

```
code/
├── core/           # 核心领域层：模型、解析、渲染、规则、漂移检测、索引、回写
├── app/            # 应用服务层：FlowService 门面、FileScanner、FlowServiceFactory
├── lang/
│   ├── api/        # LanguageProvider 接口定义
│   └── java/       # Java / Kotlin 解析实现
├── llm/
│   ├── api/        # LlmProvider 接口 + LlmPrompt 中间类型
│   ├── openai/     # OpenAI / 兼容接口实现
│   └── claude/     # Anthropic Claude 实现
└── host/
    ├── cli/        # 命令行宿主（已实现）
    └── idea-plugin/# IntelliJ IDEA 插件宿主（已实现）
```

### 1.2 分层依赖

```
┌──────────────────────────────────────┐
│            host 层（宿主）             │
│  cli / idea-plugin / vscode-ext / …  │
└──────────────────┬───────────────────┘
                   │ 调用
┌──────────────────▼───────────────────┐
│         app 层（应用服务门面）          │
│   FlowService 接口 + FlowServiceImpl  │
└───────┬──────────────────┬───────────┘
        │ 调用              │ 调用
┌───────▼──────┐   ┌───────▼──────────┐
│   core 层    │   │   lang / llm 层   │
│ 各引擎 + 模型 │   │ 语言 / LLM 提供者  │
└──────────────┘   └──────────────────┘
```

`core` 和 `app` 层对语言、宿主、图表格式均无硬依赖——只依赖接口，具体实现由运行时注入。

### 1.3 core 层内部结构

```
core/src/main/kotlin/flowdoc/core/
├── model/      # 领域模型：FlowAnnotation、CodeUnit、DiagramType/Format 等
├── parser/     # 注解解析器（扫描 → 提取 → 验证 → 归并）
├── render/     # 图表渲染器（FlowchartRenderer、SequenceRenderer、CallGraphRenderer）
├── rules/      # 规约引擎（RULE-01 ～ RULE-07）
├── drift/      # LLM 漂移检测引擎
├── index/      # 索引引擎（byFlowId、byFile、callGraph）
├── log/        # 滚动文件日志器（~/.flowdoc/flowdoc.log）
└── writeback/  # EditOp 回写器（将修改写回源文件）
```

### 1.4 关键领域模型

**CodeUnit（密封类层次）**

```kotlin
sealed class CodeUnit {
    abstract val id: String
    abstract val annotations: List<FlowAnnotation>

    data class ClassUnit(val qualifiedName: String, val methods: List<MethodUnit>, ...)
    data class MethodUnit(val methodName: String, val callEdges: List<CallEdge>, ...)
    data class BlockUnit(val blockId: String, val label: String?, ...)
}
```

**DiagramOutput（渲染结果）**

```kotlin
data class DiagramOutput(
    val type: DiagramType,                        // FLOWCHART / SEQUENCE / CALL_GRAPH
    val format: DiagramFormat,                    // MERMAID（已实现）/ PLANTUML / GRAPHVIZ（预留）
    val content: String,                          // 交给渲染引擎的 Mermaid 文本
    val nodeLinks: Map<String, SourceLocation>,   // 节点 ID → 源码位置（IDE 跳转用）
    val callNodeExpansionMap: Map<String, String>,          // 可展开节点 ID → callId（按需展开子流程）
    val multiImplExpansionMap: Map<String, List<ImplOption>> // 多实现类节点 ID → 候选实现列表
)
```

- `nodeLinks`：点击图表节点时，IDE 宿主通过此 Map 跳转到对应源码行。
- `callNodeExpansionMap`：子调用节点默认折叠；节点右上角蓝色 **`+`** 圆形按钮点击后将对应 callId 加入 `expandedCallIds` 重新渲染展开，再次点击收起。步骤节点内含被调用方 `@flow` 注解时同理。
- `multiImplExpansionMap`：当被调用方有多个实现类时，节点右上角显示紫色 **`?`** 圆形按钮，点击后弹出实现类选择器；选定后转变为普通可展开节点（加入 `implOverrides` 重新渲染），右键"展开 N 层"也支持先选择实现类再展开。

### 1.5 扩展点

四个扩展点互相正交，可独立演进：

| 扩展点 | 接口 | 模块 | 当前实现 |
|---|---|---|---|
| 新编程语言 | `LanguageProvider` | `lang/api` | Java（`lang/java`，基于 JavaParser AST） |
| 新宿主环境 | `FlowService`（门面） | `app` | CLI、IDEA 插件 |
| 新 LLM 提供者 | `LlmProvider` | `llm/api` | OpenAI、Claude、DeepSeek、通义千问 |
| 图表可视化方案 | `DiagramViewerProvider` | `host/idea-plugin` | Mermaid.js + svg-pan-zoom |

**接入新语言**：在 `lang/` 下实现 `LanguageProvider`，注册到工厂。框架按文件扩展名自动路由。

```kotlin
interface LanguageProvider {
    val languageId: String
    val supportedExtensions: Set<String>
    fun parse(file: SourceFile): ParseResult
    fun writeAnnotation(unit: CodeUnit, annotation: FlowAnnotation): List<EditOp>
}
```

**接入新宿主**：在 `host/` 下依赖 `app` 模块，通过 `FlowService` 门面获取全部能力。

```kotlin
val service = FlowServiceFactory().build()
// 文件保存 → 增量更新索引
service.onFileChanged(IndexEvent.FileModified(path), project)
// 光标悬停 → 查注解 → 渲染图表
service.getDiagram(flowId, DiagramType.FLOWCHART, DiagramFormat.MERMAID, 0, project)
// 点击节点 → 跳转源码
diagram.nodeLinks[nodeId]?.let { navigateTo(it.file, it.startLine) }
```

**接入新 LLM**：实现 `LlmProvider` 接口，`LlmPrompt(systemPrompt, userMessage)` 作为与 API 格式无关的中间表示。

---

## 1.6 Claude Code Skill：批量注解

项目内置了一个 Claude Code Skill，解决"AI 起草注解只能逐个方法触发"的问题。

**安装**：将 `skills/flowdoc-annotate/` 目录复制到 `~/.claude/skills/flowdoc-annotate/`，即可在任意项目中使用。

```powershell
# Windows
Copy-Item -Recurse skills\flowdoc-annotate "$env:USERPROFILE\.claude\skills\flowdoc-annotate"
```

```bash
# macOS / Linux
cp -r skills/flowdoc-annotate ~/.claude/skills/flowdoc-annotate
```

**用法**：在 Claude Code 中输入：

```
/flowdoc-annotate                               # 处理当前项目所有 Java 文件
/flowdoc-annotate src/main/java/com/example    # 只处理指定目录
/flowdoc-annotate --dry-run                    # 预览，不写回
/flowdoc-annotate --public-only               # 只处理 public 方法
```

Skill 采用 **Javadoc 描述性标签 + 方法体内联步骤** 风格：在 Javadoc 中写入 `@flow.id`、`@flow.summary`、`@flow.actor`、`@flow.error`、`@flow.note`、`@flow.layer`、`@flow.tag` 等描述性标签，在方法体内通过 `// @flow`、`// @flow.branch`、`// @flow.loop`、`// @flow.catch` 标注流程步骤；大项目（>30 文件）按 Service → Controller → Repository 顺序分批处理。

---

## 2. 构建与安装

### 2.1 前置条件

- **JDK 21+**（未安装时 Gradle Toolchain 会自动下载）
- 首次构建需网络（从 Maven Central 拉取依赖，约 50 MB）

> **Windows 中文路径说明**：Gradle daemon 以 UTF-8 写 argfile，但 Windows JVM launcher 以 GBK 读取，含中文字符的路径会损坏。项目已将所有构建输出重定向到 `C:\tmp\flowdoc-build\`。请确保 `C:\tmp\` 目录存在（`mkdir C:\tmp`）。

### 2.2 CLI

```powershell
# Windows — 生成含启动脚本的分发目录（推荐）
.\gradlew.bat :host-cli:installDist
$env:PATH += ";C:\tmp\flowdoc-build\host-cli\install\flowdoc\bin"
```

```bash
# macOS / Linux
./gradlew :host-cli:installDist
export PATH="$PATH:$(pwd)/host-cli/build/install/flowdoc/bin"
```

Fat JAR（无需配置 PATH）：

```powershell
.\gradlew.bat :host-cli:jar
java -jar C:\tmp\flowdoc-build\host-cli\libs\host-cli-0.1.0.jar --help
```

### 2.3 IDEA 插件

> **前置条件**：本机已安装 IntelliJ IDEA 2023.3 及以上版本。

```powershell
.\gradlew.bat :host-idea-plugin:buildPlugin
# 产物：C:\tmp\flowdoc-build\host-idea-plugin\distributions\host-idea-plugin-0.1.0.zip
```

安装：**Settings → Plugins → ⚙ → Install Plugin from Disk…** 选择上述 zip 文件，重启 IDEA。

若 IDEA 不在默认路径，编辑 `host/idea-plugin/build.gradle.kts` 中的 `localPath.set("D:/IDEA2023")`。

### 2.4 验证与测试

```bash
flowdoc --help          # 应列出 parse、render、check、search、drift、draft 六个子命令

.\gradlew.bat test      # 全量测试（Windows）
./gradlew test          # 全量测试（macOS / Linux）
```

---

## 3. 使用指南

### 3.1 CLI

#### 快速上手

**① 添加注解**

```java
/**
 * @flow.id order.create.v1
 * @flow.summary 处理用户下单：校验参数、锁定库存、持久化订单
 * @flow.group  订单管理
 * @flow.actor  User, OrderService, InventoryService, OrderDB
 * @flow.error  InsufficientStockException -> 释放库存锁，返回业务错误
 * @flow.note   步骤 2-3 在同一个数据库事务内执行
 */
public OrderResponse createOrder(OrderRequest req) {
    // @flow 校验订单参数
    validateRequest(req);
    // @flow 锁定库存 [to:InventoryService]
    inventory.lock(req.items());
    // @flow 持久化订单 [to:OrderDB]
    return orderRepo.save(Order.from(req));
}
```

**② 解析项目**

```bash
flowdoc parse --root ./src
```

**③ 渲染图表**

```bash
flowdoc render order.create.v1 --root ./src              # 步骤流程图（默认）
flowdoc render order.create.v1 --root ./src --type sequence  # 泳道时序图
```

将输出的 Mermaid 代码粘贴到 [mermaid.live](https://mermaid.live) 或 Markdown ` ```mermaid ` 块中渲染。

**④ 规约检查**

```bash
flowdoc check --root ./src    # 通过 → 退出码 0；有违规 → 退出码 1
```

**⑤ LLM 辅助（可选）**

```bash
flowdoc draft order.create.v1 --root ./src --api-key $OPENAI_API_KEY  # 起草注解
flowdoc drift order.create.v1 --root ./src --api-key $OPENAI_API_KEY  # 检测漂移
```

#### 命令参考

| 命令 | 说明 | 关键选项 |
|---|---|---|
| `parse` | 扫描项目，列出所有 `@flow.*` 注解位置 | `--root <路径>` |
| `render` | 渲染指定 flowId 的图表，输出 Mermaid 代码 | `--type flowchart\|sequence\|call_graph`，`--depth N` |
| `check` | 执行 RULE-01 ～ RULE-07 规约检查 | `--fail-on error\|warning` |
| `search` | 在 summary / step / actor / note 中全文检索 | `<关键词>` |
| `drift` | LLM 检测注解与代码语义漂移 | `--api-key`，`--model`，`--base-url` |
| `draft` | LLM 分析代码，生成注解草稿（不自动写回） | `--api-key`，`--model`，`--base-url` |

`--base-url` 支持代理或私有部署（Azure OpenAI、Ollama 等 OpenAI 兼容接口）。

---

### 3.2 IntelliJ IDEA 插件

#### 已实现功能

| 功能 | 说明 |
|---|---|
| **项目级索引** | 启动时全量扫描，文件保存时增量更新（后台线程，线程安全） |
| **流程注解 Tab** | JCEF 内嵌浏览器渲染 Mermaid 流程图；支持流程图 / 时序图 / 调用图切换；子调用节点右上角蓝色 `+` 按钮按需展开/折叠，多实现类时显示紫色 `?` 按钮弹出选择器；点击节点跳转源码；右键菜单支持"折叠全部"与"展开 N 层" |
| **流程总览 Tab** | 树形列表展示所有带 `@flow.group` 注解的流程；条目依次显示 summary、`#tag` 标签徽章、HTTP badge、类#方法名；支持按名称/flowId/标签关键词过滤；点击条目切换到"流程注解"并渲染对应图 |
| **代码结构 Tab** | 基于 PSI 生成类继承图 / 调用图 / 包结构图；支持节点展开/折叠、包钻取、`@flow` 节点金色高亮 |
| **图节点跳转** | 点击图中任意叶节点，编辑器自动跳转到对应源码行 |
| **Gutter 图标** | 含 `@flow.*` 注解的方法左侧显示图标，点击打开对应流程图 |
| **Hover Tooltip** | 光标悬停在注解方法名上，弹出注解详情摘要 |
| **规约 Inspection** | RULE-01 ～ RULE-07，ERROR 红色波浪线，WARNING 黄色波浪线，与 Problems 面板集成 |
| **AI 起草注解** | 右键 → FlowDoc → AI 起草注解；预览后一键写回 |
| **漂移检测** | 右键 → FlowDoc → 检测注解漂移；展示差异，可应用 LLM 建议 |
| **Live Template** | `flow` + Tab 展开完整 Javadoc 骨架；`flowid` + Tab 插入 id+summary 行 |
| **导出图表** | 工具栏导出按钮 → SVG（矢量）或 PNG（截图） |

> **当前限制**：Gutter 图标和 Inspection 仅支持 Java；LLM 功能需先在 Settings 配置 API Key。

#### Settings 配置

**Settings → Tools → FlowDoc**

**LLM 配置**

| 配置项 | 说明 | 默认值 |
|---|---|---|
| **提供者** | OpenAI / Claude (Anthropic) / DeepSeek / 通义千问 | OpenAI |
| **API Key** | 所选提供者的密钥（通过系统密钥管理器存储，不写入配置文件） | — |
| **Base URL** | 代理或私有部署地址（仅 OpenAI 模式显示） | OpenAI 官方地址 |
| **模型 ID** | 下拉选择或手动输入 | `gpt-4o-mini` / `claude-sonnet-4-6` |
| **测试连接** | 立即验证 API Key 和模型是否可用 | — |

**规约检查配置**（实时生效）

| 配置项 | 对应规则 | 默认值 |
|---|---|---|
| 仅检查 public 方法 | RULE-01 | 开启 |
| 最大步骤数 | RULE-02 | 10 |
| Summary 最大长度 | RULE-03 | 200 字符 |
| 注解覆盖率要求 % | RULE-07 | 0（不启用） |

#### 使用方式

**流程注解（"流程注解"标签页）**

- 点击方法左侧 Gutter 图标，或直接打开 FlowDoc Tool Window
- 工具栏下拉菜单切换图表类型（流程图 / 时序图 / 调用图），点击**刷新**重新渲染
- 可展开节点右上角蓝色 **`+`** 按钮：点击展开子流程（变为 **`−`**），再次点击收起；展开状态跨次渲染保留
- 多实现类节点右上角紫色 **`?`** 按钮：点击弹出实现类选择器，选定后展开对应实现的子流程；右键"展开 N 层"同样支持先选实现类
- 右键可展开节点：**折叠全部** 或 **展开 N 层**（自动处理实际深度不足的情况）
- 点击节点本身（避开展开按钮）：跳转到对应源码行
- 工具栏**导出**按钮：导出 SVG 或 PNG

**流程总览（"流程总览"标签页）**

- 展示所有带 `@flow.group` 注解的流程，按分组名称字母排序
- 每个条目依次显示：**summary**（主要标识）→ **`#标签`** 徽章（绿松石色，来自 `@flow.tag`）→ HTTP badge → 类#方法名
- 顶部搜索栏可按名称、flowId 或标签关键词实时过滤
- 点击流程条目自动切换到"流程注解"并渲染对应图

**代码结构（"代码结构"标签页）**

- 工具栏选择**范围**（当前文件 / 包 / 项目）和**图类型**（类继承 / 调用图 / 包结构）
- 点击类节点展开/折叠成员；点击包节点钻取进入该包的类继承视图（< 后退返回上层）
- `@flow` 注解的节点以金色高亮显示，附注 summary

**通用**

- 每次保存（Ctrl+S）自动触发增量索引更新
- AI 起草注解：光标在无注解方法内 → 右键 → FlowDoc → AI 起草注解
- 漂移检测：光标在有注解方法内 → 右键 → FlowDoc → 检测注解漂移
- 日志：`~/.flowdoc/flowdoc.log`，单文件上限 5 MB，保留 7 天归档

---

## 4. 注解语法与规约

### 4.1 标签速查

> 所有 `@flow.*` 标签均写在方法的 Javadoc 注释中；`// @flow` 系列写在方法体内。

| 标签 | 形式 | 格式 | 必填 | 用途 |
|---|---|---|---|---|
| `@flow` | Javadoc | `<描述>` | 推荐 | `@flow.summary` 的简写 |
| `@flow.id` | Javadoc | `<模块>.<功能>.<版本>` | 自动生成 UUID | 全局唯一标识符 |
| `@flow.summary` | Javadoc | 单行文本，≤ 200 字符 | **必填** | 业务语义一句话描述 |
| `@flow.group` | Javadoc | `<分组名称>` | 否 | 流程总览标签页的分组依据 |
| `@flow.tag` | Javadoc | `Tag1, Tag2, …` | 否 | 流程标签（在"流程总览"中以 `#tag` 徽章展示，可搜索） |
| `@flow.layer` | Javadoc | `<层级名称>` | 否 | 架构层（渲染为 Mermaid subgraph） |
| `@flow.step` | Javadoc | `N [类型] <描述>` | 否 | Javadoc 内定义有序步骤 |
| `@flow.actor` | Javadoc | `Actor1, Actor2, …` | 否 | 参与者（时序图泳道） |
| `@flow.call` | Javadoc | `<flowId>` | 否 | 显式声明对其他流程的调用依赖 |
| `@flow.input` | Javadoc | `<描述>` | 否 | 输入参数文档 |
| `@flow.output` | Javadoc | `<描述>` | 否 | 返回值文档 |
| `@flow.error` | Javadoc | `<异常类> -> <处理方式>` | 否 | 异常处理路径（渲染为红色虚线分支） |
| `@flow.note` | Javadoc | 任意文本（支持多行续行） | 否 | 约束、前提或补充说明 |
| `// @flow` | 内联 | `<描述>` | — | 方法体步骤，按出现顺序编号 |
| `// @flow.branch` | 内联 | `<描述>` | — | 分支决策步骤（菱形），自动展开 if/switch 各路径 |
| `// @flow.loop` | 内联 | `<描述>` | — | 循环步骤（平行四边形） |
| `// @flow.catch` | 内联 | `<描述>` | — | 异常捕获步骤（橙色矩形） |

所有内联步骤均可附加方向标记（用于时序图）：`[from:Actor]`、`[to:Actor]`，可组合：`// @flow 发送验证码 [to:VerifyService]`。

---

### 4.2 两种注解形式

`@flow` 注解分为两个层次，可单独使用，也可组合使用：

**Javadoc 注解**：写在方法 Javadoc 中，描述流程全局属性（标识、摘要、参与者等）。

**内联步骤**：在方法体内用 `// @flow <描述>` 逐段标注，步骤随代码分散在各逻辑段落前，无需手动编号。

**组合规则**

| Javadoc 是否有 `@flow.step` | 方法体内联 `// @flow` | 实际使用的步骤来源 |
|---|---|---|
| 有（Javadoc 显式步骤） | 有/无 | Javadoc 步骤优先，忽略内联 |
| 无 | 有 | 使用内联步骤 |
| 无 Javadoc | 有 | 自动创建最小注解（UUID flowId，方法名为 summary） |

**示例：两种形式组合使用**

```java
/**
 * @flow.id   order.create.v1
 * @flow.summary 处理用户下单
 * @flow.group  订单管理
 * @flow.actor  User, OrderService, InventoryService
 * @flow.error  InsufficientStockException -> 释放库存锁，返回业务错误
 */
public OrderResponse createOrder(OrderRequest req) {

    // @flow 校验订单参数
    validateRequest(req);
    checkUserBalance(req.userId());

    // @flow 锁定库存 [to:InventoryService]
    inventory.lock(req.items());

    // @flow 持久化订单
    return orderRepo.save(Order.from(req));
}
```

上述代码中，Javadoc 提供流程的全局描述，方法体内的三条 `// @flow` 自动成为步骤 1、2、3。

---

### 4.3 标识与分类

#### `@flow` / `@flow.summary` — 流程描述（必填）

一句话描述方法的业务语义。`@flow <描述>` 是 `@flow.summary <描述>` 的简写。

```java
/** @flow 用户下单主流程 */
public OrderResponse createOrder(OrderRequest req) { ... }
```

#### `@flow.id` — 全局唯一标识符

推荐格式：`<模块>.<功能>.<版本>`，如 `order.create.v1`。省略时自动生成 UUID，但若需要被 `@flow.call` 引用，必须手动指定。

版本号变更表示语义不兼容的改动；同一代码单元只能有一个 `@flow.id`。

```
合法示例：
  order.create.v1         订单模块，创建功能
  payment.refund.v2       支付模块，退款，v2 表示不兼容变更
  user.auth.login.v1      用户模块，认证子模块，登录
```

#### `@flow.group` — 业务分组

将流程归入业务分组，使其出现在 IDEA 插件"流程总览"标签页中，便于按功能模块快速浏览。不影响流程图的渲染。

```java
/**
 * @flow.id     order.create.v1
 * @flow.summary 处理用户下单
 * @flow.group  订单管理        ← 在"流程总览"中归入"订单管理"分组
 */
```

#### `@flow.layer` — 架构层级

标记方法所属的架构层（如 `Controller`、`Service`、`Repository`）。渲染时，本方法的所有节点会被包裹在以 layer 为标题的 Mermaid subgraph 中，在多层展开的流程图中便于区分各层。

```java
/**
 * @flow.id    order.create.v1
 * @flow.summary 处理用户下单
 * @flow.layer  Service          ← 渲染为 subgraph Service
 */
```

#### `@flow.tag` — 流程标签

为流程添加横切关注点标签，逗号分隔多个值。标签与 `@flow.group`（父子树形分组）的区别：同一流程可同时拥有多个标签，用于描述技术特征或业务属性；标签不影响分组层级，只在流程总览中以绿松石色 `#tag` 徽章展示，并支持关键词过滤。

```java
/**
 * @flow.id    auth.sendSmsCode.v1
 * @flow.summary 发送短信验证码
 * @flow.group  认证
 * @flow.tag   短信, 外部依赖, 限流     ← 在"流程总览"中显示为 #短信 #外部依赖 #限流
 */
```

流程总览中的展示效果：

```
📄 发送短信验证码  #短信 #外部依赖 #限流  POST /api/auth/sms-code  AuthController#sendSmsCode
```

---

### 4.4 步骤定义

步骤是流程图的主体，有两种定义方式：

#### Javadoc 形式：`@flow.step`

适合整体设计阶段先定义流程再实现代码的场景。格式：`@flow.step N [类型] <描述>`

```java
/**
 * @flow.summary 通过第三方网关处理支付
 * @flow.step 1 验证金额和账户余额
 * @flow.step 2 [branch] 根据支付方式选择网关
 * @flow.step 3 冻结账户资金
 * @flow.step 4 调用支付网关
 * @flow.error  GatewayTimeoutException -> 触发异步对账
 */
public PaymentResult processPayment(PaymentRequest req) { ... }
```

#### 内联形式：`// @flow`

适合代码已存在、按实际执行顺序标注的场景。步骤随代码行的顺序自动编号，无需手动写序号。

```java
public PaymentResult processPayment(PaymentRequest req) {
    // @flow 验证金额和账户余额
    validate(req);
    // @flow.branch 根据支付方式选择网关
    switch (req.paymentType()) { ... }
    // @flow 冻结账户资金
    accountService.freeze(req.accountId(), req.amount());
    // @flow 调用支付网关 [to:GatewayAPI]
    return gateway.charge(req);
}
```

#### 步骤类型标记

步骤节点的类型决定流程图的节点形状和颜色：

| 类型 | Javadoc 写法 | 内联写法 | 节点样式 |
|---|---|---|---|
| 普通（默认） | `@flow.step 1 描述` | `// @flow 描述` | 矩形（白色） |
| 分支 | `@flow.step 2 [branch] 描述` | `// @flow.branch 描述` | 菱形（黄色） |
| 循环 | `@flow.step 3 [loop] 描述` | `// @flow.loop 描述` | 平行四边形（绿色） |
| 捕获 | `@flow.step 4 [catch] 描述` | `// @flow.catch 描述` | 矩形（橙色） |

> `@flow.error` 与 `[catch]` 的区别：`@flow.error` 表示可能抛出的异常（渲染为从末尾步骤出发的虚线异常分支）；`[catch]` 表示代码中实际的 catch 块（渲染为正常流程中的一个步骤节点）。

---

### 4.5 参与者与调用声明

#### `@flow.actor` — 时序图参与者

逗号分隔的角色列表，渲染时序图时作为泳道（participant）。建议与 `[from:X]`/`[to:Y]` 配合使用，精确描述每条消息的发送方和接收方。

```java
/**
 * @flow.actor User, AuthService, UserAccountService, VerifyCodeService
 */
public void sendSmsCode(SmsRequest req) {
    // @flow.branch 根据用途选择分支 [from:User] [to:AuthService]
    switch (req.purpose()) { ... }
    // @flow 发送验证码 [to:VerifyCodeService]
    verifyCodeService.sendCode(req.phone(), req.purpose());
}
```

#### `@flow.call` — 显式调用依赖

声明本流程调用了另一个流程，用于构建调用图（`call_graph` 图类型），也可在 IDEA 插件中展开子流程。通常无需手动写——FlowDoc 会通过 AST 自动识别被调方是否有 `@flow` 注解并生成调用边；仅当自动识别失败时需手动补充。

```java
/**
 * @flow.call  inventory.lock.v1
 * @flow.call  payment.charge.v1
 */
public OrderResponse createOrder(OrderRequest req) { ... }
```

---

### 4.6 补充说明标签

这四个标签增加流程的可读性，不影响图表渲染结构，按需使用：

| 标签 | 格式 | 说明 |
|---|---|---|
| `@flow.input` | `<类型描述>` | 输入参数文档 |
| `@flow.output` | `<类型描述>` | 返回值文档 |
| `@flow.error` | `<异常类> -> <处理方式>` | 异常处理路径，渲染为红色虚线分支 |
| `@flow.note` | 任意文本（多行续行） | 约束、前提条件或补充说明 |

```java
/**
 * @flow.summary 处理用户下单
 * @flow.input   OrderRequest { items, userId, couponId }
 * @flow.output  OrderResponse { orderId, totalAmount, status }
 * @flow.error   InsufficientStockException -> 解锁库存，返回业务错误
 * @flow.error   PaymentFailException -> 取消订单，通知用户重试
 * @flow.note    步骤 2-3 在同一数据库事务内执行
 * @flow.note    幂等保证：同一 orderId 的重复请求直接返回已有订单
 */
public OrderResponse createOrder(OrderRequest req) { ... }
```

---

### 4.7 结构自动展开（AST 驱动）

三种带结构的内联注解（`// @flow.branch`、`// @flow.loop`、`// @flow.catch`）均通过 **JavaParser AST** 自动分析紧随其后的对应语句，将内部的 `// @flow` 步骤展开为结构化流程图——无需改动代码结构，只需在各路径 / 循环体 / catch 块内正常书写 `// @flow` 注释即可。

> AST 解析失败（语法不完整）时自动降级为普通节点（保留原有渲染，不展开路径）。

#### 4.7.1 分支展开：`// @flow.branch`

自动分析紧随其后的 `if / switch` 语句，将各路径内的步骤展开为分叉流程图。

```java
// @flow.branch 根据短信用途选择处理路径      ← 渲染为菱形决策节点
switch (req.purpose()) {
    case REGISTER -> {
        // @flow 检测手机号是否已注册          ← REGISTER 路径步骤
        if (userAccountService.existsByPhone(req.phone())) {
            throw new ConflictException("已注册");  // ← AST 自动检测为提前退出
        }
    }
    case LOGIN, RESET_PASSWORD -> {
        // @flow 检测手机号是否已注册          ← LOGIN/RESET_PASSWORD 路径步骤
        // @flow 校验频率限制
        if (!userAccountService.existsByPhone(req.phone())) {
            throw new NotFoundException("未注册");
        }
    }
}
// @flow 发送验证码                          ← 只有未提前退出的路径汇入这里
verifyCodeService.sendCode(req.phone(), req.purpose());
```

渲染结果示意：

```
{根据短信用途选择处理路径}
  -->|REGISTER|              [检测手机号是否已注册] --> ([提前退出])
  -->|LOGIN, RESET_PASSWORD| [检测手机号是否已注册] --> [校验频率限制] --> [发送验证码]
```

**路径退出检测规则**

| 场景 | 检测方式 | 渲染结果 |
|---|---|---|
| 路径末尾是 `return` / `throw` | AST 自动检测 | 连接到"提前退出"椭圆，不汇入主流 |
| 路径末尾是 `break` / 隐式结束 | AST 自动检测 | 连接到下一个主流步骤（汇合点） |
| 路径内无 `// @flow` 注释 | — | 只有带标签的边，无中间节点 |

**支持的语法**：传统 `switch`（`case X:` + `break`）、Arrow-style switch（Java 14+，`case X -> { ... }`）、`if / else if / else` 链、多标签合并（`case A, B -> { ... }` → 条件标签 `"A, B"`）。

#### 4.7.2 循环展开：`// @flow.loop`

自动分析紧随其后的 `for / foreach / while / do-while` 语句，将循环体内的步骤展开为子链，并添加虚线回边表示"继续循环"。

```java
// @flow.loop 遍历订单项处理库存              ← 渲染为平行四边形节点（循环头）
for (OrderItem item : req.items()) {
    // @flow 检查库存是否充足                 ← 循环体步骤 1
    inventory.check(item);
    // @flow 锁定库存                        ← 循环体步骤 2
    inventory.lock(item);
}
// @flow 持久化订单                          ← 循环结束后继续
orderRepo.save(Order.from(req));
```

渲染结果示意：

```
[/遍历订单项处理库存/]
  --> [检查库存是否充足] --> [锁定库存]
  -.->|"继续"| [/遍历订单项处理库存/]   ← 虚线回边，表示循环
  --> [持久化订单]                       ← 循环退出后的主流步骤
```

**支持的循环语法**：`for`（含复杂初始化）、`foreach`（增强 for）、`while`、`do-while`。

#### 4.7.3 异常捕获展开：`// @flow.catch`

自动分析紧随其后的 `try-catch-finally` 语句，将 try 体、各 catch 子句、finally 块内的步骤分别展开为独立路径；catch 路径用虚线箭头（`-.->`) 与正常路径区分。

```java
// @flow.catch 处理支付异常                  ← 渲染为橙色矩形节点
try {
    // @flow 调用支付网关 [to:GatewayAPI]    ← try 路径步骤（实线箭头）
    gateway.charge(req);
    // @flow 更新账户余额
    accountService.debit(req.amount());
} catch (GatewayTimeoutException e) {
    // @flow 触发异步对账                    ← catch 路径步骤（虚线箭头）
    reconcileService.scheduleAsync(req.traceId());
} catch (InsufficientFundsException e) {
    // @flow 返回余额不足错误               ← catch 路径步骤（虚线箭头）
    throw new BusinessException("余额不足");
} finally {
    // @flow 记录支付日志                   ← finally 路径步骤（实线箭头）
    auditLog.record(req);
}
```

渲染结果示意：

```
[处理支付异常]
  --> [调用支付网关] --> [更新账户余额]       ← try 路径（实线）
  -.->|GatewayTimeoutException| [触发异步对账]  ← catch 路径（虚线）
  -.->|InsufficientFundsException| [返回余额不足错误]
  --> [记录支付日志]                          ← finally 路径（实线）
```

**支持的结构**：`try-catch`、`try-catch-finally`、多 catch 子句、`multi-catch`（`catch (A | B e)`）。

---

### 4.8 各语言注解写法

**Java / Kotlin（Javadoc / KDoc）**

```java
/**
 * @flow.id   payment.process.v1
 * @flow.summary 通过第三方网关处理支付
 * @flow.actor  User, PaymentService, GatewayAPI, AccountDB
 * @flow.error  GatewayTimeoutException -> 触发异步对账流程
 */
public PaymentResult processPayment(PaymentRequest req) { ... }
```

**Python（Docstring，需实现 `lang-python` 模块）**

```python
def create_order(request: OrderRequest) -> Order:
    """
    @flow.id order.create.python.v1
    @flow.summary 创建订单并检查库存
    @flow.error InsufficientStockError -> 释放库存，返回错误
    """
```

**TypeScript（JSDoc，需实现 `lang-typescript` 模块）**

```typescript
/**
 * @flow.id payment.process.ts.v1
 * @flow.summary 前端支付流程：唤起收银台并处理回调
 * @flow.actor User, PaymentPage, PaymentAPI
 */
async function processPayment(req: PaymentRequest): Promise<PaymentResult> { ... }
```

---

### 4.9 规约检查规则

FlowDoc 内置 7 条规约规则，在 IDEA Inspection 和 CLI `flowdoc check` 中共用同一套实现。

| 规则 | 级别 | 触发条件 |
|---|---|---|
| `RULE-01` | WARNING / ERROR | 代码单元缺少 `@flow` 注解（WARNING）；有注解但 `@flow.summary` 为空（ERROR） |
| `RULE-02` | WARNING | `@flow.step` 数量超过上限（Settings 可配，默认 10） |
| `RULE-03` | WARNING | `@flow.summary` 长度超过上限（Settings 可配，默认 200 字符） |
| `RULE-04` | ERROR | `@flow.id` 格式不合法（含空格、特殊字符；合法格式为语义 ID 或 UUID） |
| `RULE-05` | ERROR | `@flow.id` 在项目中重复出现 |
| `RULE-06` | WARNING | `@flow.call` 引用了项目中不存在的 flowId（悬空引用） |
| `RULE-07` | WARNING | 项目注解覆盖率低于配置阈值（默认 0%，即不启用） |

CLI `--fail-on` 参数控制退出码：`--fail-on error`（默认）仅对 ERROR 返回退出码 1；`--fail-on warning` 对 WARNING 及以上均返回 1。

---

## 5. 常见问题

**Q：Windows 构建时提示路径相关错误？**

A：确保 `C:\tmp\` 目录存在且当前用户有写权限（`mkdir C:\tmp`）。这是 Windows GBK/UTF-8 编码差异的规避措施。

**Q：`flowdoc` 命令找不到，即使已加入 PATH？**

A：重新打开终端窗口刷新 PATH。也可用 Fat JAR 方式（`java -jar host-cli-0.1.0.jar`）完全规避 PATH 配置。

**Q：`drift` / `draft` 命令提示 API 错误？**

A：确认 `--api-key` 正确。需代理访问 OpenAI 时，设置 `HTTPS_PROXY` 环境变量，或用 `--base-url` 指向兼容端点（Azure OpenAI、Ollama 等）。

**Q：支持哪些 LLM？**

A：IDEA 插件在 Settings 中切换：
- **OpenAI**：官方接口及兼容 Chat Completion API 的端点（Azure、Ollama 等）
- **Claude (Anthropic)**：原生 Messages API（`/v1/messages`）
- **DeepSeek**：兼容 OpenAI，默认 Base URL `https://api.deepseek.com`，支持 `deepseek-chat`、`deepseek-reasoner`
- **通义千问（阿里云百炼）**：兼容 OpenAI，默认 Base URL `https://dashscope.aliyuncs.com/compatible-mode/v1`，API Key 在阿里云百炼控制台申请

**Q：注解写在接口方法上还是实现类上？**

A：推荐写在**实现类**方法上，以便关联 `callEdges`（调用图需要此信息）。接口上的注解也会被提取，但不含调用边数据。

**Q：`@flow.id` 可以省略吗？**

A：可以。FlowDoc 会自动生成 UUID。若需要被 `@flow.call` 引用或通过 CLI 按 ID 查询，建议手动指定有意义的 ID。

**Q：IDEA 插件安装后 Tool Window 没有内容？**

A：项目打开后自动触发全量索引，完成前面板为空。若等待数秒后仍无内容，确认项目中存在含 `@flow.*` 注解的 Java 文件，并查看 `~/.flowdoc/flowdoc.log` 中的错误信息。

**Q：IDEA 插件支持哪些 IDEA 版本？**

A：当前支持 IDEA 2023.3 及以上（`sinceBuild = 233`）。若使用更低版本，需在 `host/idea-plugin/build.gradle.kts` 中调整 `sinceBuild` 并重新构建。

**Q：构建插件时提示找不到 IDEA 路径？**

A：编辑 `host/idea-plugin/build.gradle.kts`，将 `localPath.set("D:/IDEA2023")` 改为本机 IDEA 的实际安装路径（可在 **Help → About** 中查看）。

**Q：修改代码后 Gutter 图标和 Inspection 没有更新？**

A：保存文件（Ctrl+S）自动触发增量索引。如需手动刷新，点击 Tool Window 工具栏的**刷新**按钮，或在"流程总览"标签页底部点击刷新图标。
