package flowdoc.lang.java

import com.github.javaparser.JavaParser as JpParser
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration
import com.github.javaparser.ast.body.FieldDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.comments.JavadocComment
import com.github.javaparser.ast.NodeList
import com.github.javaparser.ast.expr.AnnotationExpr
import com.github.javaparser.ast.expr.MethodCallExpr
import com.github.javaparser.ast.expr.NormalAnnotationExpr
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr
import flowdoc.core.log.FlowDocLog
import flowdoc.core.model.*
import flowdoc.lang.ParseError
import flowdoc.lang.ParseResult
import flowdoc.lang.SourceFile
import java.nio.file.Path
import java.util.UUID

private val log = FlowDocLog.getLogger("lang-java/JavaParser")

/**
 * Java 源文件解析器：通过 JavaParser AST 扫描 Java 源文件，提取类、方法、字段声明，
 * 并构建对应的 [CodeUnit] 树。
 *
 * ### 实现策略（JavaParser AST，无正则）：
 * 使用 JavaParser（com.github.javaparser:javaparser-core）对源文件进行完整的语法分析，
 * 生成 AST 后遍历 CompilationUnit 的 top-level 类型声明，提取：
 * - 类和接口声明（ClassOrInterfaceDeclaration）
 * - 方法声明（MethodDeclaration）
 * - 字段声明（FieldDeclaration）
 * - 方法体内的调用边（MethodCallExpr，含有接收者的跨类调用与无接收者的本地/递归调用）
 *
 * 优点：
 * - 正确处理泛型（如 `Map<String, Integer>` 参数）
 * - 正确处理嵌套类、lambda、多行方法签名
 * - 不受注释内容影响（注释由 JavaParser 独立管理）
 * - Javadoc 从 AST Comment 节点直接提取，无需向上扫描行号
 *
 * ### 识别范围：
 * - top-level 类/接口（含 abstract、final 修饰符）
 * - 类内的所有可见性方法（abstract 方法无方法体，跳过内联步骤提取）
 * - 类内的字段声明（多变量声明仅取第一个变量的名称）
 * - 方法体内的方法调用边（`receiver.method(` 跨类调用与 `method(` 本地/递归调用）
 *
 * ### 已知局限：
 * - 不处理嵌套类（内部类、匿名类）
 * - 无接收者的本地调用（如 `localMethod()`）callee 仅为方法名，缺少类名限定，
 *   渲染器按"同名 + 有 @flow 注解 + 同类递归"规则解析，极少数同名跨类场景可能误判
 *
 * @param extractor Javadoc 提取器，负责解析 @flow 注释（可在测试中替换）
 */
class JavaParser(private val extractor: JavaAnnotationExtractor = JavaAnnotationExtractor()) {

    companion object {
        /** JavaParser 配置：支持 Java 17 语法（records、sealed classes 等） */
        private val JP_CONFIG = ParserConfiguration().apply {
            setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17)
        }

        /** 方法级 HTTP 路由注解名 → HTTP 方法 */
        private val HTTP_METHOD_ANNOTATIONS = mapOf(
            "GetMapping"    to "GET",
            "PostMapping"   to "POST",
            "PutMapping"    to "PUT",
            "DeleteMapping" to "DELETE",
            "PatchMapping"  to "PATCH"
        )
    }

    /**
     * 解析 Java 源文件，返回包含 ClassUnit 的 [ParseResult]。
     *
     * @param file 源文件（含路径、内容、语言 ID）
     * @return 解析结果（ClassUnit 列表 + 错误列表）
     */
    fun parse(file: SourceFile): ParseResult {
        val start = System.currentTimeMillis()
        val lines = file.content.lines()
        val path  = file.path
        log.debug("parse: ${path.fileName} — ${lines.size} line(s)")

        val jpResult = JpParser(JP_CONFIG).parse(file.content)
        if (!jpResult.isSuccessful) {
            val errors = jpResult.problems.mapNotNull { prob ->
                val line = prob.location
                    .flatMap { tokenRange -> tokenRange.toRange() }
                    .map { range -> range.begin.line }
                    .orElse(1)
                log.debug("parse: problem at line $line — ${prob.message}")
                ParseError(prob.message, SourceLocation(path, line, 1, line, 1))
            }
            log.warn("parse: ${path.fileName} — ${errors.size} parse problem(s), returning empty result")
            return ParseResult(emptyList(), errors)
        }

        val cu          = jpResult.result.get()
        val packageName = cu.packageDeclaration.map { it.nameAsString }.orElse("")
        val units       = mutableListOf<CodeUnit>()

        // 只处理 top-level 类型（cu.types 不包含嵌套类/匿名类）
        for (typeDecl in cu.types) {
            if (typeDecl is ClassOrInterfaceDeclaration) {
                processClass(typeDecl, packageName, lines, path)?.let { units.add(it) }
            }
            // EnumDeclaration、AnnotationDeclaration 等暂不处理
        }

        val totalAnns = units.sumOf { u ->
            u.annotations.size + if (u is CodeUnit.ClassUnit) u.methods.sumOf { it.annotations.size } else 0
        }
        log.debug("parse: ${path.fileName} done in ${System.currentTimeMillis() - start}ms — " +
            "${units.size} class(es), $totalAnns annotation(s)")
        return ParseResult(units = units, errors = emptyList())
    }

    /**
     * 处理单个类/接口声明，提取其方法和字段，构建 [CodeUnit.ClassUnit]。
     */
    private fun processClass(
        classDecl: ClassOrInterfaceDeclaration,
        packageName: String,
        lines: List<String>,
        path: Path
    ): CodeUnit.ClassUnit? {
        val className     = classDecl.nameAsString
        val qualifiedName = if (packageName.isNotEmpty()) "$packageName.$className" else className
        val startLine     = classDecl.begin.map { it.line }.orElse(1)
        val endLine       = classDecl.end.map { it.line }.orElse(startLine)

        // 从 AST Comment 节点重建原始注释文本
        val javadocText = extractRawComment(classDecl.comment.orElse(null))
        val annotations = if (javadocText != null) listOfNotNull(extractor.parseAnnotation(javadocText)) else emptyList()

        val methods  = mutableListOf<CodeUnit.MethodUnit>()
        val fields   = mutableListOf<FieldInfo>()
        val basePath = extractBasePath(classDecl)

        for (fieldDecl in classDecl.fields) {
            processField(fieldDecl, path)?.let { fields.add(it) }
        }
        for (methodDecl in classDecl.methods) {
            processMethod(methodDecl, qualifiedName, lines, path, basePath)?.let { methods.add(it) }
        }

        log.debug("parse: class '$qualifiedName' at line $startLine..$endLine, " +
            "${methods.size} method(s), ${fields.size} field(s), annotation=${annotations.isNotEmpty()}")

        return CodeUnit.ClassUnit(
            id              = qualifiedName,
            name            = className,
            location        = SourceLocation(path, startLine, 1, endLine, 1),
            annotations     = annotations,
            originalComment = javadocText,
            qualifiedName   = qualifiedName,
            superClass      = classDecl.extendedTypes.firstOrNull()?.nameAsString,
            interfaces      = classDecl.implementedTypes.map { it.nameAsString },
            methods         = methods.toList(),
            fields          = fields.toList()
        )
    }

    /**
     * 处理字段声明，提取字段名和类型，构建 [FieldInfo]。
     * 多变量声明（如 `int x, y;`）只取第一个变量。
     */
    private fun processField(fieldDecl: FieldDeclaration, path: Path): FieldInfo? {
        val variable  = fieldDecl.variables.firstOrNull() ?: return null
        val startLine = fieldDecl.begin.map { it.line }.orElse(1)
        val endLine   = fieldDecl.end.map { it.line }.orElse(startLine)
        return FieldInfo(
            name     = variable.nameAsString,
            type     = fieldDecl.elementType.asString(),
            location = SourceLocation(path, startLine, 1, endLine, 1)
        )
    }

    /**
     * 处理方法声明，提取签名、调用边和内联步骤，构建 [CodeUnit.MethodUnit]。
     *
     * 若方法为抽象方法（无方法体），跳过调用边提取和内联步骤扫描。
     */
    private fun processMethod(
        methodDecl: MethodDeclaration,
        containingClass: String,
        lines: List<String>,
        path: Path,
        basePath: String? = null
    ): CodeUnit.MethodUnit? {
        val methodName  = methodDecl.nameAsString
        val startLine   = methodDecl.begin.map { it.line }.orElse(1)
        val endLine     = methodDecl.end.map { it.line }.orElse(startLine)

        val visibility  = when {
            methodDecl.isPublic    -> Visibility.PUBLIC
            methodDecl.isProtected -> Visibility.PROTECTED
            methodDecl.isPrivate   -> Visibility.PRIVATE
            else                   -> Visibility.PACKAGE_PRIVATE
        }

        // Javadoc / 注释提取
        // 传入 unitId 作为 hint，使缺省 flow.id 时生成的 UUID 在多次解析间保持稳定，
        // 避免索引键漂移导致已显示的流程图在文件编辑后无法刷新（参见 FlowDiagramPanel 的 onIndexRebuilt 流程）。
        val unitId      = "$containingClass.$methodName"
        val javadocText = extractRawComment(methodDecl.comment.orElse(null))
        val annotations = if (javadocText != null) listOfNotNull(extractor.parseAnnotation(javadocText, unitId))
                          else emptyList<FlowAnnotation>()

        // 参数列表
        val params = methodDecl.parameters.map { p ->
            ParamInfo(name = p.nameAsString, type = p.typeAsString)
        }
        val returnType = methodDecl.typeAsString
        val paramsStr  = params.joinToString(", ") { "${it.type} ${it.name}" }
        val signature  = "${visibility.name.lowercase()} $returnType $methodName($paramsStr)"

        // 调用边 + 内联步骤（仅有方法体时提取）
        var callEdges   = emptyList<CallEdge>()
        var inlineSteps = emptyList<FlowStep>()

        methodDecl.body.ifPresent { body ->
            val bodyBeginLine = body.begin.map { it.line }.orElse(startLine)
            val bodyEndLine   = body.end.map { it.line }.orElse(endLine)

            // 调用边：收集方法体内所有方法调用。
            // - 有显式接收者（scope）：callee = "receiver.method"，用于跨类/跨实例调用解析
            // - 无接收者（本地同类方法，含递归自调用）：callee = "method"
            //   渲染器据此展开同类被调方法的子流程图、识别递归调用
            //   （参见 [flowdoc.core.render.FlowchartRenderer.resolveCalleeForStep]）
            callEdges = body.findAll(MethodCallExpr::class.java)
                .map { callExpr ->
                    val callee   = callExpr.scope
                        .map { "$it.${callExpr.nameAsString}" }
                        .orElse(callExpr.nameAsString)
                    val callLine = callExpr.begin.map { it.line }.orElse(startLine)
                    val callCol  = callExpr.begin.map { it.column }.orElse(1)
                    CallEdge(
                        caller       = "$containingClass.$methodName",
                        callee       = callee,
                        calleeFlowId = null,
                        location     = SourceLocation(path, callLine, callCol, callLine, callCol)
                    )
                }

            // 内联步骤：startIdx = bodyBeginLine（0-based，{后的第一行）
            //           endIdx   = bodyEndLine - 1（0-based，exclusive，}前的最后一行）
            inlineSteps = InlineFlowScanner.scan(lines, bodyBeginLine, bodyEndLine - 1, path)
        }

        val finalAnnotations = mergeInlineSteps(annotations, inlineSteps, methodName, unitId)
        val httpEndpoint     = detectHttpEndpoint(methodDecl.annotations, basePath)

        if (finalAnnotations.isNotEmpty()) {
            log.info("parse: annotated method '$unitId' " +
                "line $startLine → flowId=${finalAnnotations.first().flowId}" +
                if (httpEndpoint != null) ", http=${httpEndpoint.method} ${httpEndpoint.path}" else "")
        }

        return CodeUnit.MethodUnit(
            id              = unitId,
            name            = methodName,
            location        = SourceLocation(path, startLine, 1, endLine, 1),
            annotations     = finalAnnotations,
            originalComment = javadocText,
            signature       = signature,
            visibility      = visibility,
            returnType      = returnType,
            parameters      = params,
            callEdges       = callEdges,
            blocks          = emptyList(),
            httpEndpoint    = httpEndpoint
        )
    }

    /**
     * 将内联步骤合并到 Javadoc 注解中。
     *
     * 合并策略（优先级从高到低）：
     * 1. Javadoc 注解中已有显式 `@flow.step` → 保持原样，忽略内联步骤
     * 2. Javadoc 注解存在但无步骤 + 有内联步骤 → 用内联步骤填充
     * 3. 无 Javadoc 注解 + 有内联步骤 → 自动创建最小注解（UUID flowId，方法名为 summary）
     * 4. 无任何步骤 → 返回原注解列表
     */
    private fun mergeInlineSteps(
        javadocAnnotations: List<FlowAnnotation>,
        inlineSteps: List<FlowStep>,
        methodName: String,
        unitIdHint: String? = null
    ): List<FlowAnnotation> {
        if (inlineSteps.isEmpty()) return javadocAnnotations
        return when {
            javadocAnnotations.isEmpty() -> listOf(
                FlowAnnotation(
                    // 使用 unitIdHint 派生确定性 UUID，避免每次重新解析生成不同 ID 导致索引键漂移
                    flowId  = if (!unitIdHint.isNullOrBlank())
                                  UUID.nameUUIDFromBytes(unitIdHint.toByteArray(Charsets.UTF_8)).toString()
                              else
                                  UUID.randomUUID().toString(),
                    summary = methodName,
                    actors  = emptyList(),
                    steps   = inlineSteps,
                    calls   = emptyList(),
                    inputs  = emptyList(),
                    outputs = emptyList(),
                    errors  = emptyList(),
                    notes   = emptyList()
                )
            )
            javadocAnnotations.first().steps.isEmpty() ->
                listOf(javadocAnnotations.first().copy(steps = inlineSteps))
            else -> javadocAnnotations  // Javadoc 显式步骤优先
        }
    }

    /**
     * 检查类是否为 Spring MVC/WebFlux 控制器，并提取类级 @RequestMapping 基础路径。
     * 非控制器类返回 null。
     */
    private fun extractBasePath(classDecl: ClassOrInterfaceDeclaration): String? {
        val isController = classDecl.annotations.any { it.nameAsString in setOf("RestController", "Controller") }
        if (!isController) return null
        return classDecl.annotations
            .firstOrNull { it.nameAsString == "RequestMapping" }
            ?.let { extractAnnotationStringValue(it) }
    }

    /**
     * 从方法注解中识别 HTTP 端点（@GetMapping / @PostMapping / … / @RequestMapping），
     * 将方法路径与类级基础路径拼接后返回 [HttpEndpoint]，无匹配注解则返回 null。
     */
    private fun detectHttpEndpoint(
        methodAnnotations: NodeList<AnnotationExpr>,
        basePath: String?
    ): HttpEndpoint? {
        for (ann in methodAnnotations) {
            val httpMethod = HTTP_METHOD_ANNOTATIONS[ann.nameAsString] ?: continue
            return HttpEndpoint(httpMethod, joinPaths(basePath, extractAnnotationStringValue(ann)))
        }
        val reqMapping = methodAnnotations.firstOrNull { it.nameAsString == "RequestMapping" } ?: return null
        val httpMethod = extractRequestMethod(reqMapping) ?: "GET"
        return HttpEndpoint(httpMethod, joinPaths(basePath, extractAnnotationStringValue(reqMapping)))
    }

    /** 从注解表达式中提取 value/path 属性的字符串值（支持字符串字面量和数组，取第一个）。 */
    private fun extractAnnotationStringValue(ann: AnnotationExpr): String = when (ann) {
        is SingleMemberAnnotationExpr -> stripAnnotationValue(ann.memberValue.toString())
        is NormalAnnotationExpr       -> ann.pairs
            .firstOrNull { it.nameAsString == "value" || it.nameAsString == "path" }
            ?.value?.toString()?.let { stripAnnotationValue(it) } ?: ""
        else                          -> ""
    }

    /** 从 @RequestMapping 的 method 属性中提取 HTTP 方法名，无此属性则返回 null。 */
    private fun extractRequestMethod(ann: AnnotationExpr): String? {
        if (ann !is NormalAnnotationExpr) return null
        val value = ann.pairs.firstOrNull { it.nameAsString == "method" }?.value?.toString() ?: return null
        return HTTP_METHOD_ANNOTATIONS.values.firstOrNull { it in value }
    }

    /** 去除注解字符串值的引号；数组形式 `{"a","b"}` 取第一个元素。 */
    private fun stripAnnotationValue(raw: String): String {
        val s = raw.trim()
        return if (s.startsWith("{")) {
            s.removePrefix("{").removeSuffix("}").split(",").first().trim().trim('"')
        } else {
            s.trim('"')
        }
    }

    /** 将基础路径与方法路径拼接，规范化斜杠。 */
    private fun joinPaths(base: String?, method: String): String {
        val b = base?.trimEnd('/') ?: ""
        val m = if (method.isNotEmpty() && !method.startsWith("/")) "/$method" else method
        return if (b.isEmpty()) m else if (m.isEmpty()) b else "$b$m"
    }

    /**
     * 从 JavaParser Comment 节点重建原始注释文本（含边界符号）。
     *
     * JavaParser 的 [Comment.content] 是不含边界符的纯内容文本：
     * - JavadocComment：`/**` 和 `*/` 之间的内容
     * - BlockComment：`/*` 和 `*/` 之间的内容
     * - LineComment：`//` 之后的内容
     *
     * [AnnotationParser.preprocessComment] 期望收到含边界符的原始文本，
     * 因此此处补全边界符以保持与后续解析流程的兼容性。
     */
    private fun extractRawComment(comment: com.github.javaparser.ast.comments.Comment?): String? {
        return when (comment) {
            is JavadocComment                                         -> "/**${comment.content}*/"
            is com.github.javaparser.ast.comments.BlockComment       -> "/*${comment.content}*/"
            is com.github.javaparser.ast.comments.LineComment        -> "//${comment.content}"
            else                                                      -> null
        }
    }
}
