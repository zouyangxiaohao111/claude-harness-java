package com.nexusai.application.agent.tool.impl;

import com.nexusai.application.agent.subagent.AgentDefinition;
import com.nexusai.application.agent.tool.AgentToolConstants;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.tool.ToolNameConstants;
import com.nexusai.application.agent.tool.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * [S4] resolveAgentTools 调 filterToolsForAgent RED-GREEN 双证测试 (P1 差异项 5).
 *
 * <p>规则九 (验证意图): CC {@code resolveAgentTools} (agentToolUtils.ts:122-225) 内部必调
 * {@code filterToolsForAgent} (:142) 剔除 Agent/TaskOutput/ExitPlanMode 等递归/主线程抽象工具.
 * Java 旧实现 :1025-1039 {@code subagentToolRegistry.all()} 全量返回不调 filter = 双路径漂移风险
 * (过滤靠 SubagentTool.createSubagentToolRegistry 外层做). 若 resolveAgentTools 未过滤,
 * ALL_AGENT_DISALLOWED_TOOLS 里的工具会漏进子 Agent 工具池 (递归风险).
 *
 * <p>测试方式: resolveAgentTools 是 package-private, 用真实 ToolRegistry + Mockito Tool mock
 * 直接调用. RED 依据: 回退 all() 全量返回 → Agent/TaskOutput 未过滤 (断言红).
 */
@DisplayName("[S4] resolveAgentTools 内部调 filterToolsForAgent (ALL_AGENT_DISALLOWED_TOOLS 剔除)")
class ResolveAgentToolsTest {

    private static Tool tool(String name) {
        Tool t = mock(Tool.class);
        when(t.name()).thenReturn(name);
        // ToolRegistry.all() 过滤 isEnabled() (ToolRegistry.java:371) — mock 默认 false → 注册了也拿不到
        when(t.isEnabled()).thenReturn(true);
        return t;
    }

    private static SubagentExecutor executorWith(ToolRegistry registry) {
        return new SubagentExecutor(registry, null, null, null, null, "model", "system-prompt");
    }

    private static AgentDefinition builtInWildcardAgent() {
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of("*"))
            .build();
    }

    private static AgentDefinition builtInByNameAgent() {
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of("Bash", "NotExist"))
            .build();
    }

    private static AgentDefinition builtInEmptyToolsAgent() {
        // 显式空列表 = CC tools: [] (非 undefined) — 非 wildcard, by-name 循环零次 ⇒ 返回空集, 不拒启.
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of())
            .build();
    }

    private static AgentDefinition builtInOmittedToolsAgent() {
        // 省略 tools = CC undefined → wildcard, 继承父池全部工具.
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .build();
    }

    private static AgentDefinition builtInAllUnrecognizedAgent() {
        // 显式按名声明, 但两个名字都不在池中.
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of("NoSuchTool", "AlsoMissing"))
            .build();
    }

    private static AgentDefinition builtInUnavailableToolAgent() {
        // 显式点名一个「在池中但被 filterToolsForAgent 过滤」的工具 (ExitPlanMode ∈ ALL_AGENT_DISALLOWED).
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of(ToolNameConstants.EXIT_PLAN_MODE_TOOL_NAME))
            .build();
    }

    private static AgentDefinition builtInStarPlusByNameAgent() {
        // [IMP-SUB-18] 多元素含 '*' → 非 wildcard (CC :163-165 length===1), 走 by-name.
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of("*", "Bash"))
            .build();
    }

    private static AgentDefinition builtInByNamePlusStarAgent() {
        // [IMP-SUB-18] 逆序含 '*' → 同样非 wildcard, 走 by-name.
        return AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of("Bash", "*"))
            .build();
    }

    @Test
    @DisplayName("wildcard agent: ALL_AGENT_DISALLOWED_TOOLS (Agent/ExitPlanMode) 被过滤 (CC agentToolUtils.ts:142)")
    void resolveAgentTools_shouldFilterDisallowedTools_forWildcard() {
        // WHY: Agent/ExitPlanMode 是递归/主线程抽象工具 — 漏进子 Agent 池 = 嵌套子 Agent 递归风险.
        //   CC constants/tools.ts:36-46 ALL_AGENT_DISALLOWED_TOOLS（2.1.328 已移除 TaskOutput 条目）.
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(tool(ToolNameConstants.FILE_READ_TOOL_NAME));
        registry.register(tool(AgentToolConstants.AGENT_TOOL_NAME));          // Agent — 必须被过滤
        registry.register(tool(ToolNameConstants.EXIT_PLAN_MODE_TOOL_NAME));  // ExitPlanMode — 必须被过滤

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInWildcardAgent());

        assertThat(resolved).extracting(Tool::name)
            .as("ALL_AGENT_DISALLOWED_TOOLS 必须剔除 (Agent/ExitPlanMode), 保留 Bash/Read")
            .containsExactly(ToolNameConstants.BASH_TOOL_NAME, ToolNameConstants.FILE_READ_TOOL_NAME)
            .doesNotContain(AgentToolConstants.AGENT_TOOL_NAME, ToolNameConstants.EXIT_PLAN_MODE_TOOL_NAME);
    }

    @Test
    @DisplayName("by-name 解析: 仅解析声明的工具名, 不存在的名静默跳过 (CC :175-216 valid/invalid 拆分)")
    void resolveAgentTools_shouldResolveByName_notReturnAll() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(tool(ToolNameConstants.FILE_READ_TOOL_NAME));

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInByNameAgent());

        assertThat(resolved).extracting(Tool::name)
            .as("tools=['Bash','NotExist'] → 只解析 Bash (NotExist 不存在, 静默跳过)")
            .containsExactly(ToolNameConstants.BASH_TOOL_NAME);
    }

    @Test
    @DisplayName("built-in agent 不触发 CUSTOM_AGENT_DISALLOWED 追加过滤 (CC source==='built-in' 分支)")
    void resolveAgentTools_builtIn_shouldNotApplyCustomDisallow() {
        // WHY: CC filterToolsForAgent (:144 isBuiltIn) — built-in agent 跳过 CUSTOM_AGENT_DISALLOWED
        //   (自定义 agent 额外 disallow). 若误当 custom, 语义漂移.
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInWildcardAgent());

        assertThat(resolved).extracting(Tool::name)
            .as("built-in wildcard 保留 Bash (custom disallow 不生效)")
            .contains(ToolNameConstants.BASH_TOOL_NAME);
    }

    @Test
    @DisplayName("显式空 tools 列表 → 返回空集, 不拒启 (CC 2.1.334: tools: [] ⇒ tt=\"\", 放行)")
    void resolveAgentTools_explicitEmptyList_shouldReturnEmptyTools() {
        // WHY: CC 2.1.334 (abs=363,553,002) ft = tt!=="" && ... ; tools: [] 走 by-name 循环
        //   零次, invalid/unavailable 均为空 ⇒ tt="" ⇒ 不拒启, 以零工具正常启动.
        //   旧实现把空列表当「全部落空」拒启, 过度严格 (比 CC 更严也是偏离).
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(tool(ToolNameConstants.FILE_READ_TOOL_NAME));

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInEmptyToolsAgent());

        assertThat(resolved).as("tools: [] → 空集, 不拒启").isEmpty();
    }

    @Test
    @DisplayName("by-name 全不识别 → 拒启, 消息带未识别名 (CC: tt=\"unrecognized [...]\" + te非空)")
    void resolveAgentTools_byNameAllUnrecognized_shouldRefuse() {
        // WHY: CC 2.1.334 (abs=363,553,002) 唯一拒启条件: 显式按名、resolved 为空、invalid 非空、
        //   父池非空、非 wildcard. 消息三段之一 "unrecognized [a, b]" 必须带出未识别名.
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME)); // 父池非空

        assertThatThrownBy(() -> executorWith(registry).resolveAgentTools(builtInAllUnrecognizedAgent()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("zero tools")
            .hasMessageContaining("refusing")
            .hasMessageContaining("unrecognized")
            .hasMessageContaining("NoSuchTool")
            .hasMessageContaining("AlsoMissing");
    }

    @Test
    @DisplayName("显式按名、名在池但被过滤 (unavailable) → 拒启, 消息带 not available 段 (CC tt 第二段)")
    void resolveAgentTools_byNameRecognizedButFiltered_shouldRefuse() {
        // WHY: CC 2.1.334 (abs=363,634,858/363,553,002) 名在池但被 Rf 过滤 → unavailableTools,
        //   同样令 tt 非空 ⇒ 拒启, 文案 "not available to subagents [...]". 本仓以
        //   ALL_AGENT_DISALLOWED_TOOLS 中的 ExitPlanMode 作为「在池但被过滤」的现成替身, 不改过滤逻辑.
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));                       // 父池非空
        registry.register(tool(ToolNameConstants.EXIT_PLAN_MODE_TOOL_NAME));             // 在池, 但被过滤

        assertThatThrownBy(() -> executorWith(registry).resolveAgentTools(builtInUnavailableToolAgent()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("zero tools")
            .hasMessageContaining("refusing")
            .hasMessageContaining("not available to subagents")
            .hasMessageContaining(ToolNameConstants.EXIT_PLAN_MODE_TOOL_NAME);
    }

    @Test
    @DisplayName("wildcard 且父池为空 → 放行, 返回空集 (CC: hasWildcard=true ⇒ ft=false)")
    void resolveAgentTools_wildcardWithEmptyPool_shouldNotRefuse() {
        // WHY: CC 2.1.334 hasWildcard=true 使拒启条件不成立; 父池为空时 tt 虽空也放行.
        ToolRegistry registry = new ToolRegistry(); // 父池为空

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInWildcardAgent());

        assertThat(resolved).as("wildcard + 空父池 → 空集, 不拒启").isEmpty();
    }

    @Test
    @DisplayName("省略 tools 且父池为空 → 放行, 返回空集 (CC: undefined = 继承父池, 零工具合法)")
    void resolveAgentTools_omittedToolsWithEmptyPool_shouldNotRefuse() {
        // WHY: CC tools 省略 = 继承父会话全部工具 (SDK schema 原文); 父池为空是合法零工具启动.
        ToolRegistry registry = new ToolRegistry(); // 父池为空

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInOmittedToolsAgent());

        assertThat(resolved).as("省略 tools + 空父池 → 空集, 不拒启").isEmpty();

        // F3: 父池非空但通配展开后为空（唯一工具被过滤）也不得拒启 — CC hasWildcard 使 ft=false,
        //   与 Gt!==undefined 豁免同效; fork/exact-tools 走 resolveAgentTools(def, exempt=true) 亦不拒启.
        ToolRegistry filteredEmpty = new ToolRegistry();
        filteredEmpty.register(tool(ToolNameConstants.EXIT_PLAN_MODE_TOOL_NAME));
        assertThat(executorWith(filteredEmpty).resolveAgentTools(builtInOmittedToolsAgent()))
            .as("省略 tools + 父池工具全被过滤 → 空集, 不拒启").isEmpty();
    }

    @Test
    @DisplayName("['*','x'] 多元素含 * → by-name 精确解析, Read 不得因 * 全量漏入 (IMP-SUB-18 安全边界)")
    void resolveAgentTools_starPlusByName_shouldNotPassAll() {
        // WHY: 旧 usesAllTools()=tools().contains("*") 判 wildcard → ['*','Bash'] 全量放行,
        //   Read 等未声明工具漏进子 Agent 池. CC hasWildcard 要求 length===1 && [0]==='*'
        //   (agentToolUtils.ts:163-165) → 本输入走 by-name 循环, '*' 不命中任何工具名, 仅 Bash.
        //   若回退 contains("*"), 本用例变红 (规则九红线).
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(tool(ToolNameConstants.FILE_READ_TOOL_NAME));

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInStarPlusByNameAgent());

        assertThat(resolved).extracting(Tool::name)
            .as("tools=['*','Bash'] → by-name 精确解析: 仅 Bash, Read 不得因 '*' 全量漏入")
            .containsExactly(ToolNameConstants.BASH_TOOL_NAME);
    }

    @Test
    @DisplayName("['x','*'] 多元素含 * (逆序) → by-name 精确解析, 不得全量放行")
    void resolveAgentTools_byNamePlusStar_shouldNotPassAll() {
        // WHY: 逆序含 '*' 同样触发旧 contains("*") 误判 (元素相等) → 全量放行; CC 精确
        //   ['*'] 单元素判定 → 本输入走 by-name, 仅 Bash, Read 不漏入.
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(tool(ToolNameConstants.FILE_READ_TOOL_NAME));

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInByNamePlusStarAgent());

        assertThat(resolved).extracting(Tool::name)
            .as("tools=['Bash','*'] → by-name 精确解析: 仅 Bash, Read 不得全量漏入")
            .containsExactly(ToolNameConstants.BASH_TOOL_NAME);
    }

    @com.nexusai.application.agent.tool.ExclusiveTool
    static class FakeExclusiveTool implements Tool {
        private final String name;
        FakeExclusiveTool(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public String description() { return "exclusive"; }
        @Override public com.fasterxml.jackson.databind.JsonNode inputSchema() {
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        }
        @Override public com.nexusai.application.agent.tool.AgentToolResult<?> execute(
                com.nexusai.application.agent.tool.ToolUseBlock call) {
            return null;
        }
    }

    @Test
    @DisplayName("CC 2.1.325 对齐: 子代理通配 = 默认池, 剔除 @ExclusiveTool")
    void resolveAgentTools_wildcard_excludesExclusiveTools() {
        // WHY: CC worker 池 = assembleToolPool(permissionContext, mcp, {skipReplFilter:true})，
        //   即「全新会话按权限上下文装配的默认池」，不是全量注册表；主线程 agent 只在 REPL 侧
        //   resolveAgentTools(..., isMainThread=true) 收窄。本仓默认池口径 = 剔除 @ExclusiveTool
        //   （W10 知识库工具默认不激活）⇒ 通配子代理也只拿 COMMON。
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(new FakeExclusiveTool("search_knowledge"));

        List<Tool> resolved = executorWith(registry).resolveAgentTools(builtInWildcardAgent());

        assertThat(resolved).extracting(Tool::name)
            .as("通配 = 默认池：保留 Bash，剔除 @ExclusiveTool")
            .containsExactly(ToolNameConstants.BASH_TOOL_NAME)
            .doesNotContain("search_knowledge");
    }

    @Test
    @DisplayName("点名 @ExclusiveTool 仍然可见（by-name 分支不受默认池限制）")
    void resolveAgentTools_byName_includesExclusiveTool() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool(ToolNameConstants.BASH_TOOL_NAME));
        registry.register(new FakeExclusiveTool("search_knowledge"));
        AgentDefinition def = AgentDefinition.BuiltInAgentDefinition.builder(
                "test-agent", "when to use", (ctx, dirs) -> "system prompt")
            .tools(List.of("search_knowledge"))
            .build();

        List<Tool> resolved = executorWith(registry).resolveAgentTools(def);

        assertThat(resolved).extracting(Tool::name)
            .as("显式点名专属工具必须生效（W10 的「在 MD 中指定就行」）")
            .containsExactly("search_knowledge");
    }
}
