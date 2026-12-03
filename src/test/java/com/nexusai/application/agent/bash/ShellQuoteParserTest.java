package com.nexusai.application.agent.bash;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ShellQuoteParser} 测试 · 对齐 CC {@code bashPipeCommand.ts rearrangePipeCommand}
 * + shell-quote parse（shellQuote.ts）。
 *
 * <p><b>WHY（意图验证 · CLAUDE.md 规则九）</b>：含管道命令的 stdin 重定向若落到管道末命令
 * （{@code eval 'cmd1 | cmd2' < /dev/null}），第一命令（如 {@code cat}）继承父 stdin 会挂起。
 * rearrange 把 {@code < /dev/null} 插到第一管道命令后（{@code cmd1 < /dev/null | cmd2}），
 * 对齐 CC 修复该 bug。无法安全 parse 时 fallback {@code 'cmd' < /dev/null}（同 CC）。
 */
@DisplayName("ShellQuoteParser 管道命令 stdin 重组（对齐 CC rearrangePipeCommand）")
class ShellQuoteParserTest {

    @Test
    @DisplayName("简单管道：< /dev/null 插到第一命令后（cat file < /dev/null | wc -l）")
    void rearrange_simplePipe_movesStdinRedirect() {
        // WHY: CC rearrangePipeCommand（bashPipeCommand.ts:11-78）——`cat file | wc -l`
        //       → buildCommandParts 重建 + `< /dev/null` 插第一管道命令后 → singleQuoteForEval。
        assertThat(ShellQuoteParser.rearrangePipeCommand("cat file | wc -l"))
            .isEqualTo("'cat file < /dev/null | wc -l'");
    }

    @Test
    @DisplayName("管道含空格参数：重建 quote 恢复 'a b' + singleQuoteForEval 转义内部单引号（对齐 CC）")
    void rearrange_pipeWithSpacedArg_quotesRestored() {
        // WHY: parse 剥引号得 `a b` 单 token，buildCommandParts quoteOne 恢复 `'a b'`（含空白→单引号）；
        //      最后 singleQuoteForEval 整体包裹时把内部 `'` 转义为 `'"'"'`（CC bashPipeCommand.ts:224-229
        //      同款——期望值含 '"'"' 即证明与 CC 一致，非未转义理想串）。
        assertThat(ShellQuoteParser.rearrangePipeCommand("cat 'a b' | grep x"))
            .isEqualTo("'cat '\"'\"'a b'\"'\"' < /dev/null | grep x'");
    }

    @Test
    @DisplayName("含 $( 命令替换 → fallback 'cmd' < /dev/null（同 CC 回退）")
    void rearrange_commandSubstitution_fallsBack() {
        // WHY: CC 对含 $() 的管道走 quoteWithEvalStdinRedirect（bashPipeCommand.ts:18-22）。
        assertThat(ShellQuoteParser.rearrangePipeCommand("echo $(date) | head"))
            .isEqualTo("'echo $(date) | head' < /dev/null");
    }

    @Test
    @DisplayName("含 $VAR 变量 → fallback（CC 回退，shell-quote 展开会丢引用）")
    void rearrange_varRef_fallsBack() {
        assertThat(ShellQuoteParser.rearrangePipeCommand("echo $HOME | head"))
            .isEqualTo("'echo $HOME | head' < /dev/null");
    }

    @Test
    @DisplayName("含控制结构 for → fallback")
    void rearrange_controlStructure_fallsBack() {
        assertThat(ShellQuoteParser.rearrangePipeCommand("for i in 1 2; do echo $i; done | grep 1"))
            .isEqualTo("'for i in 1 2; do echo $i; done | grep 1' < /dev/null");
    }

    @Test
    @DisplayName("fd 重定向保留为单单元（2>&1 不拆分）")
    void rearrange_fdRedirect_preservedAsUnit() {
        // WHY: buildCommandParts 把 2>&1 合并为单单元（bashPipeCommand.ts:111-150），
        //       避免 `< /dev/null` 插入时拆分重定向。
        assertThat(ShellQuoteParser.rearrangePipeCommand("cat file 2>&1 | grep x"))
            .isEqualTo("'cat file 2>&1 < /dev/null | grep x'");
    }

    @Test
    @DisplayName("env 赋值只 quote 值（FOO=bar cat → FOO=bar cat）")
    void rearrange_envAssignment_quotesValueOnly() {
        // WHY: buildCommandParts 对 VAR=value 只 quote 值部分（bashPipeCommand.ts:179-191）。
        assertThat(ShellQuoteParser.rearrangePipeCommand("FOO=bar cat | grep x"))
            .isEqualTo("'FOO=bar cat < /dev/null | grep x'");
    }

    @Test
    @DisplayName("反引号 → fallback（shell-quote 不处理反引号）")
    void rearrange_backtick_fallsBack() {
        assertThat(ShellQuoteParser.rearrangePipeCommand("echo `date` | head"))
            .isEqualTo("'echo `date` | head' < /dev/null");
    }

    @Test
    @DisplayName("双引号 grep 模式含竖线：重建后竖线单引号保护（不拆管道，方案B）")
    void rearrange_doubleQuotedPipePattern_quotesMeta() {
        // WHY（规则九）：用户事故命令 grep -oE "JS_A|JS_B|..." file | sort | uniq -c —— parse 剥双引号
        //   得单 token `a|b`（竖线是模式字面量，非管道），重建必须恢复引号保护；否则 eval 后 `a|b`
        //   被当管道 → 裸 `grep -oE a` 读 stdin → Java 服务 stdin 非 EOF 永久挂起（BashTool 卡到超时）。
        //   断言核心：期望值含 `'"'"'a|b'"'"'`（a|b 单引号化后经 singleQuoteForEval 转义），而非裸 `a|b`。
        assertThat(ShellQuoteParser.rearrangePipeCommand("grep -oE \"a|b\" file | wc -l"))
            .isEqualTo("'grep -oE '\"'\"'a|b'\"'\"' file < /dev/null | wc -l'");
    }

    @Test
    @DisplayName("单引号词内双引号 view-id 模式：重建保留（对照不回归）")
    void rearrange_singleQuotedViewIdPattern_stillProtected() {
        assertThat(ShellQuoteParser.rearrangePipeCommand("grep -oE 'id=\"view-x\"' f | sort -u"))
            .isEqualTo("'grep -oE '\"'\"'id=\"view-x\"'\"'\"' f < /dev/null | sort -u'");
    }

    @Test
    @DisplayName("parseShell：操作符/词/引号 token 化")
    void parseShell_tokenizes() {
        List<Object> tokens = ShellQuoteParser.parseShell("cat 'a b' | grep x");
        assertThat(tokens).hasSize(5);
        assertThat(tokens.get(0)).isEqualTo("cat");
        assertThat(tokens.get(1)).isEqualTo("a b"); // 单引号剥
        assertThat(tokens.get(2)).isInstanceOf(ShellQuoteParser.Op.class);
        assertThat(((ShellQuoteParser.Op) tokens.get(2)).op()).isEqualTo("|");
        assertThat(tokens.get(3)).isEqualTo("grep");
        assertThat(tokens.get(4)).isEqualTo("x");
    }

    @Test
    @DisplayName("单引号分支：反斜杠为字面量，不翻倍（对齐 CC singleQuoteForEval/xr）")
    void quote_singleQuotedBackslash_notDoubled() {
        // WHY: bash 单引号内反斜杠不转义；旧实现 replace("\\","\\\\") 使 grep -n '\|' 变 '\\|'
        //      → BRE 匹配 `\|public` 字面量而非 alternation，actual 输出 0 行。
        assertThat(ShellQuoteParser.quote(List.of("a\\b c"))).isEqualTo("'a\\b c'");
        assertThat(ShellQuoteParser.quote(List.of("a\\\\b c"))).isEqualTo("'a\\\\b c'");
    }

    @Test
    @DisplayName("真实 Git Bash roundtrip：单引号模式内 \\| 不翻倍，original/rewritten 均匹配 3 行")
    void rearrange_singleQuotedPatternBackslash_roundTrip() throws Exception {
        String shell;
        try {
            shell = ShellResolver.resolveShell();
        } catch (IllegalStateException e) {
            Assumptions.assumeTrue(false, "无可用 Posix shell：" + e.getMessage());
            return;
        }
        Path file = Files.createTempFile("sqp-grep-", ".txt");
        try {
            Files.write(file, List.of("class ToolRegistry", "public void register", "@Component"));
            String filePath = file.toAbsolutePath().toString().replace('\\', '/');
            String pattern = "class ToolRegistry\\|public void register\\|@Component";
            String original = "grep -n " + ShellQuoteParser.singleQuoteForEval(pattern)
                + " " + filePath + " | wc -l";
            assertMatches3(runShell(shell, original), "original");

            String rewritten = "eval " + ShellQuoteParser.rearrangePipeCommand(original);
            assertThat(rewritten).doesNotContain("\\\\|");
            assertMatches3(runShell(shell, rewritten), "rewritten");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    @DisplayName("双引号分支不变：$ / ! / 反引号仍按既有规则转义")
    void quote_doubleQuoteBranch_dollarBangBacktick_unchanged() {
        assertThat(ShellQuoteParser.quote(List.of("a'b$HOME"))).isEqualTo("\"a'b\\$HOME\"");
        assertThat(ShellQuoteParser.quote(List.of("a'b!x"))).isEqualTo("\"a'b\\!x\"");
        assertThat(ShellQuoteParser.quote(List.of("a'b`date`"))).isEqualTo("\"a'b\\`date\\`\"");
    }

    private record ShellResult(String out, String err, int exit) {
    }

    private static ShellResult runShell(String shell, String script) throws Exception {
        Process p = new ProcessBuilder(shell, "--noprofile", "--norc", "-s").start();
        try (OutputStream in = p.getOutputStream()) {
            in.write(script.getBytes(StandardCharsets.UTF_8));
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("bash timeout: " + script);
        }
        return new ShellResult(out, err, p.exitValue());
    }

    private static void assertMatches3(ShellResult result, String label) {
        assertThat(result.exit()).as(label + " exit; stderr=" + result.err()).isZero();
        assertThat(result.out().trim()).as(label + " stdout; stderr=" + result.err()).isEqualTo("3");
    }
}
