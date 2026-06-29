package flowdoc.lang.java

import flowdoc.core.model.CodeUnit
import flowdoc.core.model.FlowIndex
import flowdoc.core.model.FlowProject
import flowdoc.core.render.FlowchartRenderer
import flowdoc.lang.SourceFile
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * 端到端场景测试：复现 `ServerNamePropertyTransformerPostProcessor` 的两类问题，
 * 走完整管线（[JavaParser] → [InlineFlowScanner] → [AstBranchAnalyzer] → [FlowchartRenderer]），
 * 而非手工构造 CallEdge，以验证修复在真实解析结果上生效。
 *
 * 1. `postProcessEnvironment` 中对**无接收者本地方法** `scanPropertySources(...)` 的调用，
 *    其步骤节点应可展开为该方法的子流程图。
 * 2. `scanPropertySources` 在循环体内**递归调用自身**，应渲染出回到本流程起点的「递归」边。
 */
class ServerNameScenarioTest {

    private val src = """
        package top.test;

        public class ServerNameProc {

            /**
             * @flow.id proc.main.v1
             * @flow.summary 主流程
             */
            public void postProcessEnvironment() {
                // @flow 读取配置名
                String appName = getProp();
                if (appName == null) {
                    return;
                }
                // @flow 递归扫描所有 PropertySource，收集需要转换的配置项
                scanPropertySources(appName);
                // @flow 写入新 PropertySource
                addFirst(appName);
            }

            /**
             * @flow.id proc.scan.v1
             * @flow.summary 递归扫描所有源
             */
            private void scanPropertySources(String appName) {
                // @flow.loop 遍历所有 PropertySource
                for (Object ps : sources()) {
                    if (isComposite(ps)) {
                        // @flow 复合源递归展开处理
                        scanPropertySources(appName);
                    } else {
                        // @flow 逐个检查配置项
                        check(ps);
                    }
                }
            }

            private String getProp() { return null; }
            private java.util.List<Object> sources() { return null; }
            private boolean isComposite(Object o) { return false; }
            private void check(Object o) {}
            private void addFirst(String s) {}
        }
    """.trimIndent()

    private fun buildProject(): Pair<FlowProject, Map<String, CodeUnit.MethodUnit>> {
        val result = JavaParser().parse(SourceFile(Paths.get("ServerNameProc.java"), src, "java"))
        val units = mutableMapOf<String, CodeUnit>()
        for (u in result.units) {
            units[u.id] = u
            if (u is CodeUnit.ClassUnit) u.methods.forEach { units[it.id] = it }
        }
        val emptyIndex = FlowIndex(
            emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()
        )
        val project = FlowProject(Paths.get("."), emptyIndex, units)
        val methods = units.values.filterIsInstance<CodeUnit.MethodUnit>().associateBy { it.name }
        return project to methods
    }

    @Test
    fun `问题1 无接收者本地调用 scanPropertySources 步骤节点应可展开子流程`() {
        val (project, methods) = buildProject()
        val ppe = methods.getValue("postProcessEnvironment")
        val renderer = FlowchartRenderer()

        // 未展开：递归扫描步骤应被登记为可展开节点
        val base = renderer.render(ppe, project, 0, emptySet())
        assertTrue(base.callNodeExpansionMap.isNotEmpty(),
            "无接收者本地调用 scanPropertySources 应使其步骤节点可展开，实际：\n${base.content}")

        // 展开后应渲染 scanPropertySources 的子流程（含其循环步骤描述）
        val expanded = renderer.render(ppe, project, 0, base.callNodeExpansionMap.keys)
        assertTrue(expanded.content.contains("遍历所有 PropertySource"),
            "展开后应包含被调方法 scanPropertySources 的子流程步骤，实际：\n${expanded.content}")
    }

    @Test
    fun `问题2 scanPropertySources 循环体内递归调用应渲染递归边`() {
        val (project, methods) = buildProject()
        val scan = methods.getValue("scanPropertySources")
        val renderer = FlowchartRenderer()

        val out = renderer.render(scan, project, 0, emptySet())
        assertTrue(Regex("""-\.->\|递归\| \w+_start""").containsMatchIn(out.content),
            "循环体内递归自调用应生成回到本流程起点的「递归」边，实际：\n${out.content}")
    }
}
