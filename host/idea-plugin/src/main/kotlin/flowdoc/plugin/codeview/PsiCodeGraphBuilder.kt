package flowdoc.plugin.codeview

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.*
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import flowdoc.core.model.*
import flowdoc.plugin.util.FlowDocLogger
import java.nio.file.Path

private val log = FlowDocLogger.getLogger("idea/PsiCodeGraphBuilder")

/**
 * 使用 IntelliJ PSI 从源码中提取 [CodeGraph]。
 *
 * 只分析项目源码（过滤掉 JDK / 第三方库），避免图过于庞杂。
 */
object PsiCodeGraphBuilder {

    // ── 公开入口 ──────────────────────────────────────────────────────────────

    /**
     * 分析单个 Java 源文件，构建包含该文件所有类及其成员（字段、方法、调用关系）的 [CodeGraph]。
     *
     * @param psiFile         目标 Java 文件的 PSI 表示
     * @param flowAnnotations qualifiedName → FlowAnnotation 映射，叠加到对应方法节点上
     */
    fun buildForFile(
        psiFile: PsiJavaFile,
        flowAnnotations: Map<String, FlowAnnotation> = emptyMap()
    ): CodeGraph {
        val builder = GraphBuilder(psiFile.project, flowAnnotations)
        psiFile.classes.forEach { builder.addClass(it) }
        return builder.build()
    }

    /**
     * 分析指定包内的所有 Java 类，构建包含类继承、成员及调用关系的 [CodeGraph]。
     *
     * @param packageName     包名（如 `com.example.service`）
     * @param project         当前项目上下文，用于 PSI 查询
     * @param flowAnnotations 叠加到方法节点的 @flow 注解映射
     */
    fun buildForPackage(
        packageName: String,
        project: Project,
        flowAnnotations: Map<String, FlowAnnotation> = emptyMap()
    ): CodeGraph {
        val builder = GraphBuilder(project, flowAnnotations)
        val pkg = JavaPsiFacade.getInstance(project).findPackage(packageName)
        pkg?.getClasses(GlobalSearchScope.projectScope(project))?.forEach { builder.addClass(it) }
        return builder.build()
    }

    /**
     * 分析单个类（含其成员和调用关系），构建以该类为焦点的 [CodeGraph]。
     *
     * @param qualifiedName   类的全限定名（如 `com.example.service.OrderService`）
     * @param project         当前项目上下文
     * @param flowAnnotations 叠加到方法节点的 @flow 注解映射
     */
    fun buildForClass(
        qualifiedName: String,
        project: Project,
        flowAnnotations: Map<String, FlowAnnotation> = emptyMap()
    ): CodeGraph {
        val builder = GraphBuilder(project, flowAnnotations)
        JavaPsiFacade.getInstance(project)
            .findClass(qualifiedName, GlobalSearchScope.projectScope(project))
            ?.let { builder.addClass(it) }
        return builder.build()
    }

    /**
     * 以 [startMethodQualifiedName] 为起点，向外扩展 [depth] 层调用关系，构建调用图。
     *
     * [startMethodQualifiedName] 格式：`com.example.OrderService.createOrder`
     */
    fun buildCallGraphFrom(
        startMethodQualifiedName: String,
        project: Project,
        depth: Int = 3,
        flowAnnotations: Map<String, FlowAnnotation> = emptyMap()
    ): CodeGraph {
        val builder = GraphBuilder(project, flowAnnotations)
        val method = resolveMethod(startMethodQualifiedName, project) ?: return CodeGraph(emptyMap(), emptyList())
        builder.addMethodCallSubgraph(method, depth)
        return builder.build()
    }

    /**
     * 分析整个项目，构建包结构 + 类继承图（不含方法体）的 [CodeGraph]。
     *
     * 与 [buildForFile] / [buildForPackage] 不同：本方法只调用 [GraphBuilder.addClassShallow]，
     * 不分析方法调用关系，以避免全项目图过于庞杂，适合项目概览场景。
     *
     * @param project         当前项目上下文
     * @param flowAnnotations 叠加到类节点的 @flow 注解映射
     */
    fun buildProjectOverview(
        project: Project,
        flowAnnotations: Map<String, FlowAnnotation> = emptyMap()
    ): CodeGraph {
        val builder = GraphBuilder(project, flowAnnotations)
        val scope = GlobalSearchScope.projectScope(project)
        FileTypeIndex.getFiles(com.intellij.ide.highlighter.JavaFileType.INSTANCE, scope).forEach { vFile ->
            val psiFile = PsiManager.getInstance(project).findFile(vFile) as? PsiJavaFile ?: return@forEach
            // Only add class-level structure (no method bodies) for overview
            psiFile.classes.forEach { builder.addClassShallow(it) }
        }
        return builder.build()
    }

    // ── 内部 Builder ──────────────────────────────────────────────────────────

    /**
     * 有状态的图构建器，收集节点和边后一次性 [build] 成不可变的 [CodeGraph]。
     *
     * 节点 ID 规则：
     * - 包：`pkg:<packageName>`
     * - 类/接口/枚举：`cls:<qualifiedName>`
     * - 方法/构造器：`mth:<qualifiedName>.<methodName>`
     * - 字段：`fld:<qualifiedName>.<fieldName>`
     *
     * [visited] 防止同一类被多次添加（如同一包内多个文件引用同一类时）。
     * [primaryNodeIds] 区分"主动添加"的节点（显示在焦点图中）与"按需补充的存根节点"。
     */
    private class GraphBuilder(
        private val project: Project,
        private val flowAnnotations: Map<String, FlowAnnotation>
    ) {
        private val nodes = mutableMapOf<String, CodeGraphNode>()
        private val edges = mutableListOf<CodeEdge>()
        private val fileIndex = ProjectFileIndex.getInstance(project)
        private val visited = mutableSetOf<String>()
        private val primaryNodeIds = mutableSetOf<String>()

        fun build() = CodeGraph(nodes.toMap(), edges.toList(), primaryNodeIds.toSet())

        // ── 类（含成员） ─────────────────────────────────────────────────────

        fun addClass(psiClass: PsiClass) {
            if (!isProjectSource(psiClass)) return
            val classId = classId(psiClass) ?: return
            if (classId in visited) return
            visited.add(classId)
            primaryNodeIds.add(classId)

            // 包节点
            val pkgName = (psiClass.containingFile as? PsiJavaFile)?.packageName ?: ""
            if (pkgName.isNotBlank()) ensurePackageChain(pkgName)

            // 类节点
            val classNode = buildClassNode(psiClass, classId)
            nodes[classId] = classNode

            // 包 ⊃ 类
            if (pkgName.isNotBlank()) {
                edges += CodeEdge("pkg:$pkgName", classId, CodeEdgeType.CONTAINS)
            }

            // 继承 / 实现
            psiClass.superClass?.let { super_ ->
                if (isProjectSource(super_)) {
                    val superId = classId(super_) ?: return@let
                    ensureClassStub(super_)
                    edges += CodeEdge(classId, superId, CodeEdgeType.EXTENDS)
                }
            }
            psiClass.interfaces.forEach { iface ->
                if (isProjectSource(iface)) {
                    val ifaceId = classId(iface) ?: return@forEach
                    ensureClassStub(iface)
                    edges += CodeEdge(classId, ifaceId, CodeEdgeType.IMPLEMENTS)
                }
            }

            // 成员：字段 + 方法
            psiClass.fields.forEach  { addField(it, classId) }
            psiClass.methods.forEach { addMethod(it, classId) }
        }

        /** 只添加类头（没有方法体分析），用于项目概览 */
        fun addClassShallow(psiClass: PsiClass) {
            if (!isProjectSource(psiClass)) return
            val classId = classId(psiClass) ?: return
            if (classId in visited) return
            visited.add(classId)
            primaryNodeIds.add(classId)

            val pkgName = (psiClass.containingFile as? PsiJavaFile)?.packageName ?: ""
            if (pkgName.isNotBlank()) ensurePackageChain(pkgName)

            nodes[classId] = buildClassNode(psiClass, classId)
            if (pkgName.isNotBlank()) edges += CodeEdge("pkg:$pkgName", classId, CodeEdgeType.CONTAINS)

            psiClass.superClass?.let { super_ ->
                if (isProjectSource(super_)) {
                    val sid = classId(super_) ?: return@let
                    ensureClassStub(super_)
                    edges += CodeEdge(classId, sid, CodeEdgeType.EXTENDS)
                }
            }
            psiClass.interfaces.forEach { iface ->
                if (isProjectSource(iface)) {
                    val iid = classId(iface) ?: return@forEach
                    ensureClassStub(iface)
                    edges += CodeEdge(classId, iid, CodeEdgeType.IMPLEMENTS)
                }
            }
        }

        // ── 调用子图（BFS） ──────────────────────────────────────────────────

        /**
         * 以 [root] 为起点做 BFS，向外展开最多 [maxDepth] 层调用关系。
         *
         * 每层提取方法体中的调用（[extractCalls]），将被调用方的含类节点一并添加到图中。
         * 同一方法不重复访问（[visitedMethods] 集合保证）。
         */
        fun addMethodCallSubgraph(root: PsiMethod, maxDepth: Int) {
            val queue = ArrayDeque<Pair<PsiMethod, Int>>()
            queue.add(root to 0)
            val visitedMethods = mutableSetOf<String>()

            while (queue.isNotEmpty()) {
                val (method, depth) = queue.removeFirst()
                val mid = methodId(method) ?: continue
                if (mid in visitedMethods) continue
                visitedMethods.add(mid)

                // Ensure containing class is present
                method.containingClass?.let { cls ->
                    if (isProjectSource(cls)) {
                        val cid = classId(cls) ?: return@let
                        if (cid !in nodes) {
                            nodes[cid] = buildClassNode(cls, cid)
                            val pkg = (cls.containingFile as? PsiJavaFile)?.packageName ?: ""
                            if (pkg.isNotBlank()) {
                                ensurePackageChain(pkg)
                                if (!edges.any { it.fromId == "pkg:$pkg" && it.toId == cid })
                                    edges += CodeEdge("pkg:$pkg", cid, CodeEdgeType.CONTAINS)
                            }
                        }
                        addMethod(method, cid, analyzeBody = true)
                    }
                }

                if (depth < maxDepth) {
                    extractCalls(method).forEach { callee ->
                        queue.add(callee to depth + 1)
                    }
                }
            }
        }

        // ── 字段 ─────────────────────────────────────────────────────────────

        private fun addField(field: PsiField, parentClassId: String) {
            val fid = "fld:${field.containingClass?.qualifiedName}.${field.name}"
            val vis = visibility(field.modifierList)
            nodes[fid] = CodeGraphNode(
                id = fid, type = CodeNodeType.FIELD,
                simpleName = field.name,
                qualifiedName = "${field.containingClass?.qualifiedName}.${field.name}",
                location = elementLocation(field),
                visibility = vis,
                isStatic = field.modifierList?.hasModifierProperty(PsiModifier.STATIC) == true
            )
            edges += CodeEdge(parentClassId, fid, CodeEdgeType.CONTAINS)
        }

        // ── 方法 ─────────────────────────────────────────────────────────────

        private fun addMethod(method: PsiMethod, parentClassId: String, analyzeBody: Boolean = true) {
            val mid = methodId(method) ?: return
            if (mid in nodes) return

            val vis = visibility(method.modifierList)
            val fqn = "${method.containingClass?.qualifiedName}.${method.name}"
            val flowAnn = flowAnnotations[fqn]

            nodes[mid] = CodeGraphNode(
                id = mid,
                type = if (method.isConstructor) CodeNodeType.CONSTRUCTOR else CodeNodeType.METHOD,
                simpleName = method.name,
                qualifiedName = fqn,
                location = elementLocation(method),
                visibility = vis,
                isAbstract = method.modifierList.hasModifierProperty(PsiModifier.ABSTRACT),
                isStatic = method.modifierList.hasModifierProperty(PsiModifier.STATIC),
                docSummary = extractJavadocSummary(method),
                flowAnnotation = flowAnn
            )
            edges += CodeEdge(parentClassId, mid, CodeEdgeType.CONTAINS)

            // Check overrides
            val superMethod = method.findSuperMethods().firstOrNull { isProjectSource(it.containingClass) }
            if (superMethod != null) {
                val smid = methodId(superMethod)
                if (smid != null) {
                    ensureMethodStub(superMethod)
                    edges += CodeEdge(mid, smid, CodeEdgeType.OVERRIDES)
                }
            }

            // Analyze method body for calls
            if (analyzeBody) {
                extractCalls(method).forEach { callee ->
                    val calleeId = methodId(callee) ?: return@forEach
                    ensureMethodStub(callee)
                    if (!edges.any { it.fromId == mid && it.toId == calleeId && it.type == CodeEdgeType.CALLS })
                        edges += CodeEdge(mid, calleeId, CodeEdgeType.CALLS)
                }
                extractCreations(method).forEach { created ->
                    val cid = classId(created) ?: return@forEach
                    ensureClassStub(created)
                    if (!edges.any { it.fromId == mid && it.toId == cid && it.type == CodeEdgeType.CREATES })
                        edges += CodeEdge(mid, cid, CodeEdgeType.CREATES)
                }
            }
        }

        // ── PSI 调用提取 ─────────────────────────────────────────────────────

        /** 遍历方法体，提取所有解析成功且属于项目源码的方法调用。 */
        private fun extractCalls(method: PsiMethod): List<PsiMethod> {
            val result = mutableListOf<PsiMethod>()
            method.body?.accept(object : JavaRecursiveElementVisitor() {
                override fun visitMethodCallExpression(expr: PsiMethodCallExpression) {
                    super.visitMethodCallExpression(expr)
                    val resolved = expr.resolveMethod()
                    if (resolved != null && isProjectSource(resolved.containingClass)) {
                        result.add(resolved)
                    }
                }
            })
            return result
        }

        /** 遍历方法体，提取所有 `new Xxx()` 创建的项目类（CREATES 边）。 */
        private fun extractCreations(method: PsiMethod): List<PsiClass> {
            val result = mutableListOf<PsiClass>()
            method.body?.accept(object : JavaRecursiveElementVisitor() {
                override fun visitNewExpression(expr: PsiNewExpression) {
                    super.visitNewExpression(expr)
                    val cls = expr.classReference?.resolve() as? PsiClass
                    if (cls != null && isProjectSource(cls)) result.add(cls)
                }
            })
            return result
        }

        // ── 节点构建 ─────────────────────────────────────────────────────────

        private fun buildClassNode(psiClass: PsiClass, id: String): CodeGraphNode {
            val fqn = psiClass.qualifiedName ?: id.removePrefix("cls:")
            val flowAnn = flowAnnotations[fqn]
            return CodeGraphNode(
                id = id,
                type = when {
                    psiClass.isInterface -> CodeNodeType.INTERFACE
                    psiClass.isEnum      -> CodeNodeType.ENUM
                    else                 -> CodeNodeType.CLASS
                },
                simpleName = psiClass.name ?: fqn.substringAfterLast('.'),
                qualifiedName = fqn,
                location = elementLocation(psiClass),
                visibility = visibility(psiClass.modifierList),
                isAbstract = psiClass.modifierList?.hasModifierProperty(PsiModifier.ABSTRACT) == true,
                isInterface = psiClass.isInterface,
                docSummary = extractJavadocSummary(psiClass),
                flowAnnotation = flowAnn
            )
        }

        private fun ensureClassStub(psiClass: PsiClass) {
            val id = classId(psiClass) ?: return
            if (id !in nodes) nodes[id] = buildClassNode(psiClass, id)
        }

        private fun ensureMethodStub(method: PsiMethod) {
            val id = methodId(method) ?: return
            if (id !in nodes) {
                val vis = visibility(method.modifierList)
                nodes[id] = CodeGraphNode(
                    id = id,
                    type = if (method.isConstructor) CodeNodeType.CONSTRUCTOR else CodeNodeType.METHOD,
                    simpleName = method.name,
                    qualifiedName = "${method.containingClass?.qualifiedName}.${method.name}",
                    location = elementLocation(method),
                    visibility = vis,
                    flowAnnotation = flowAnnotations["${method.containingClass?.qualifiedName}.${method.name}"]
                )
                method.containingClass?.let { cls ->
                    val cid = classId(cls) ?: return@let
                    ensureClassStub(cls)
                    if (!edges.any { it.fromId == cid && it.toId == id && it.type == CodeEdgeType.CONTAINS })
                        edges += CodeEdge(cid, id, CodeEdgeType.CONTAINS)
                }
            }
        }

        // ── 包链 ─────────────────────────────────────────────────────────────

        /**
         * 确保从根包到 [packageName] 的完整包节点链存在，并添加父子 CONTAINS 边。
         *
         * 例如 `com.example.service` 会依次创建 `pkg:com`、`pkg:com.example`、`pkg:com.example.service`，
         * 并在相邻层之间添加 CONTAINS 边。已存在的节点和边不重复添加。
         */
        private fun ensurePackageChain(packageName: String) {
            val parts = packageName.split(".")
            var cumulative = ""
            for ((i, part) in parts.withIndex()) {
                val prev = cumulative
                cumulative = if (cumulative.isEmpty()) part else "$cumulative.$part"
                val pkgId = "pkg:$cumulative"
                if (pkgId !in nodes) {
                    nodes[pkgId] = CodeGraphNode(
                        id = pkgId, type = CodeNodeType.PACKAGE,
                        simpleName = part, qualifiedName = cumulative, location = null
                    )
                }
                if (i > 0) {
                    val parentId = "pkg:$prev"
                    if (!edges.any { it.fromId == parentId && it.toId == pkgId && it.type == CodeEdgeType.CONTAINS })
                        edges += CodeEdge(parentId, pkgId, CodeEdgeType.CONTAINS)
                }
            }
        }

        // ── 工具方法 ─────────────────────────────────────────────────────────

        /**
         * 判断类是否来自项目源码（非 JDK / 第三方 jar）。
         * 同时过滤掉 VirtualFile 为 null 的合成 PSI 类（如 Kotlin 生成类）。
         */
        private fun isProjectSource(cls: PsiClass?): Boolean {
            val vFile = cls?.containingFile?.virtualFile ?: return false
            return fileIndex.isInSourceContent(vFile) && !fileIndex.isInLibrary(vFile)
        }

        private fun isProjectSource(method: PsiMethod): Boolean =
            isProjectSource(method.containingClass)

        private fun classId(cls: PsiClass): String? =
            cls.qualifiedName?.let { "cls:$it" }

        private fun methodId(method: PsiMethod): String? {
            val cls = method.containingClass?.qualifiedName ?: return null
            return "mth:$cls.${method.name}"
        }

        private fun elementLocation(element: PsiElement): SourceLocation? {
            val file = element.containingFile ?: return null
            val vFile = file.virtualFile ?: return null
            val nioPath: Path = try { vFile.toNioPath() }
                catch (_: UnsupportedOperationException) { return null }
            val doc = FileDocumentManager.getInstance().getDocument(vFile) ?: return null
            val docLen = doc.textLength
            if (docLen == 0) return null
            // PSI 偏移量可能因文件刚保存或 PSI 缓存陈旧而超出文档范围，必须 clamp 后再查询
            val startOff = element.textOffset.coerceIn(0, docLen - 1)
            val endOff   = (element.textOffset + element.textLength - 1)
                .coerceAtLeast(startOff)
                .coerceIn(0, docLen - 1)
            return try {
                val startLine = doc.getLineNumber(startOff) + 1
                val startCol  = startOff - doc.getLineStartOffset(startLine - 1) + 1
                val endLine   = doc.getLineNumber(endOff) + 1
                val endCol    = endOff - doc.getLineStartOffset(endLine - 1) + 1
                SourceLocation(nioPath, startLine, startCol, endLine, endCol)
            } catch (e: Exception) {
                log.warn("elementLocation offset out of range for ${vFile.name} (docLen=$docLen, startOff=$startOff, endOff=$endOff): ${e.message}")
                null
            }
        }

        private fun visibility(modList: PsiModifierList?): CodeVisibility = when {
            modList == null                                    -> CodeVisibility.PACKAGE_PRIVATE
            modList.hasModifierProperty(PsiModifier.PUBLIC)   -> CodeVisibility.PUBLIC
            modList.hasModifierProperty(PsiModifier.PROTECTED)-> CodeVisibility.PROTECTED
            modList.hasModifierProperty(PsiModifier.PRIVATE)  -> CodeVisibility.PRIVATE
            else                                               -> CodeVisibility.PACKAGE_PRIVATE
        }

        private fun extractJavadocSummary(element: PsiJavaDocumentedElement): String? {
            val doc = element.docComment ?: return null
            val text = doc.descriptionElements
                .joinToString("") { it.text }
                .trim()
                .lines()
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?.take(120)
            return text?.ifBlank { null }
        }
    }

    // ── 模块级辅助 ────────────────────────────────────────────────────────────

    private fun resolveMethod(qualifiedName: String, project: Project): PsiMethod? {
        val lastDot = qualifiedName.lastIndexOf('.')
        if (lastDot <= 0) return null
        val className = qualifiedName.substring(0, lastDot)
        val methodName = qualifiedName.substring(lastDot + 1)
        val psiClass = JavaPsiFacade.getInstance(project)
            .findClass(className, GlobalSearchScope.projectScope(project)) ?: return null
        return psiClass.methods.firstOrNull { it.name == methodName }
    }
}
