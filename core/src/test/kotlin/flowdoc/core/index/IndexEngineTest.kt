package flowdoc.core.index

import flowdoc.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.nio.file.Paths

/**
 * IndexEngine 单元测试（对应测试 ID: UT-I01 ~ UT-I04）。
 *
 * ### 测试覆盖范围：
 * - UT-I01：全量构建 byFlowId 索引
 * - UT-I02：actor 维度索引（byActorIndex）
 * - UT-I03：增量更新 - 文件删除（FileDeleted 事件）
 * - UT-I04：增量更新 - 文件修改（FileModified 事件）
 *
 * ### 测试策略：
 * - 使用真实的 IndexEngine（object 单例），不 mock
 * - 每个测试用例只验证与该测试 ID 最相关的索引维度
 * - 增量更新测试先构建全量索引，再模拟变更，验证增量结果
 */
class IndexEngineTest {

    private val path1 = Paths.get("File1.java")
    private val path2 = Paths.get("File2.java")

    private fun makeAnnotation(
        flowId: String,
        actors: List<String> = emptyList(),
        calls: List<String> = emptyList()
    ) = FlowAnnotation(
        flowId = flowId,
        summary = "摘要",
        actors = actors,
        steps = emptyList(),
        calls = calls,
        inputs = emptyList(),
        outputs = emptyList(),
        errors = emptyList(),
        notes = emptyList()
    )

    /**
     * 构造 MethodUnit 辅助方法。
     *
     * 注意：file 参数目前未使用（location 固定使用 path1），
     * 是为将来扩展多文件测试保留的占位参数。
     */
    private fun makeMethod(
        id: String,
        file: Path = Paths.get("."),
        annotation: FlowAnnotation? = null
    ) = CodeUnit.MethodUnit(
        id = id,
        name = id.substringAfterLast('.'),
        location = SourceLocation(path1, 1, 1, 10, 1),  // 默认都在 path1（File1.java）
        annotations = listOfNotNull(annotation ?: makeAnnotation(id)),
        signature = "public void $id()",
        returnType = "void",
        parameters = emptyList(),
        callEdges = emptyList(),
        blocks = emptyList()
    )

    /**
     * UT-I01：全量构建 byFlowId 索引。
     *
     * 验证 `buildIndex` 能正确将两个不同 flowId 的方法都登记到 byFlowId 中，
     * 且 byFlowId 的大小等于 CodeUnit 数量（无漏登、无重复）。
     */
    @Test
    fun `UT-I01 buildIndex 应正确构建 byFlowId 索引`() {
        val m1 = makeMethod("flow.one")
        val m2 = makeMethod("flow.two").copy(
            location = SourceLocation(path2, 1, 1, 10, 1)
        )
        val index = IndexEngine.buildIndex(listOf(m1, m2))

        assertEquals(2, index.byFlowId.size)
        assertTrue(index.byFlowId.containsKey("flow.one"))
        assertTrue(index.byFlowId.containsKey("flow.two"))
    }

    /**
     * UT-I02：actor 维度索引（actorIndex）构建验证。
     *
     * actorIndex 是 actor → flowId 列表的反向索引，
     * 用于"查看某个参与者参与了哪些流程"的查询。
     *
     * 验证点：
     * - "User" 和 "Admin" 都出现在 actorIndex 的键中
     * - actorIndex["User"] 包含该方法的 flowId
     */
    @Test
    fun `UT-I02 buildIndex 应构建正确的 actorIndex`() {
        val m1 = makeMethod(
            "flow.actors",
            annotation = makeAnnotation("flow.actors", actors = listOf("User", "Admin"))
        )
        val index = IndexEngine.buildIndex(listOf(m1))

        assertTrue(index.actorIndex.containsKey("User"))
        assertTrue(index.actorIndex.containsKey("Admin"))
        assertTrue(index.actorIndex["User"]!!.contains("flow.actors"))
    }

    /**
     * UT-I03：FileDeleted 事件应从所有索引维度中移除该文件的条目。
     *
     * 场景：File1.java 中有 "flow.delete" 方法，File2.java 中有 "flow.keep" 方法。
     * 删除 File1.java 后：
     * - "flow.delete" 应从 byFlowId 中移除
     * - "flow.keep" 应保持不变（其他文件不受影响）
     * - path1（File1.java）应从 byFile 中移除
     */
    @Test
    fun `UT-I03 FileDeleted 事件应从索引中移除该文件的所有条目`() {
        val m1 = makeMethod("flow.delete")  // 在 path1 (File1.java)
        val m2 = makeMethod("flow.keep").copy(
            location = SourceLocation(path2, 1, 1, 10, 1)  // 在 path2 (File2.java)
        )
        val index = IndexEngine.buildIndex(listOf(m1, m2))

        val updatedIndex = IndexEngine.updateIndex(index, IndexEvent.FileDeleted(path1), emptyList())

        assertFalse(updatedIndex.byFlowId.containsKey("flow.delete"), "被删除的 flowId 应从索引中移除")
        assertTrue(updatedIndex.byFlowId.containsKey("flow.keep"), "其他文件的 flowId 应保留")
        assertFalse(updatedIndex.byFile.containsKey(path1), "被删除的文件应从 byFile 中移除")
    }

    /**
     * UT-I04：FileModified 事件应先移除旧 flowId 再注册新 flowId。
     *
     * 场景：File1.java 原来有 "flow.old" 方法，修改后变成 "flow.new" 方法。
     * 更新索引后：
     * - "flow.old" 应从 byFlowId 中移除（旧条目已清理）
     * - "flow.new" 应出现在 byFlowId 中（新条目已注册）
     *
     * 这是增量更新最核心的用例：保证"先清后追"的正确性。
     */
    @Test
    fun `UT-I04 FileModified 事件应正确更新该文件的索引`() {
        val oldMethod = makeMethod("flow.old")
        val index = IndexEngine.buildIndex(listOf(oldMethod))

        // 模拟文件修改后：旧方法被替换为新方法
        val newMethod = CodeUnit.MethodUnit(
            id = "flow.new",
            name = "new",
            location = SourceLocation(path1, 1, 1, 10, 1),
            annotations = listOf(makeAnnotation("flow.new")),
            signature = "public void new()",
            returnType = "void",
            parameters = emptyList(),
            callEdges = emptyList(),
            blocks = emptyList()
        )

        val updatedIndex = IndexEngine.updateIndex(
            index,
            IndexEvent.FileModified(path1),
            listOf(newMethod)
        )

        assertFalse(updatedIndex.byFlowId.containsKey("flow.old"), "旧 flowId 应被移除")
        assertTrue(updatedIndex.byFlowId.containsKey("flow.new"), "新 flowId 应被加入")
    }
}
