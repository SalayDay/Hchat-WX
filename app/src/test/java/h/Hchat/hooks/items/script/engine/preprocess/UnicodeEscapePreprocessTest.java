package h.Hchat.hooks.items.script.engine.preprocess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link UnicodeEscapePreprocess} 的回归。
 *
 * <p>背景：「日历」插件用 Unicode 转义写 emoji（彩虹图标为两个代理项），BeanShell 解析器
 * 不认，直接报 {@code EvalError: invalid unicode escape} 导致整个插件加载失败。
 *
 * <p>注意：本文件的注释与字面量都避免出现“单个反斜杠紧接 u”的写法，否则 javac 会把它
 * 当成真转义解析并报错。
 */
public class UnicodeEscapePreprocessTest {
    private static final String ESCAPE = "\\u";

    @Test
    public void convertsSingleEscape() {
        assertEquals("\"A\"", UnicodeEscapePreprocess.rewrite("\"" + ESCAPE + "0041\""));
    }

    @Test
    public void convertsSurrogatePairToRealCharacters() {
        String rewritten = UnicodeEscapePreprocess.rewrite(
                "return \"" + ESCAPE + "D83C" + ESCAPE + "DF08\";");
        assertEquals("return \"\uD83C\uDF08\";", rewritten);
        int start = rewritten.indexOf('"') + 1;
        assertEquals(1, rewritten.codePointCount(start, rewritten.length() - 2));
    }

    @Test
    public void convertsMultipleEscapesInOneLiteral() {
        assertEquals("\"雪☀\"", UnicodeEscapePreprocess.rewrite(
                "\"" + ESCAPE + "96EA" + ESCAPE + "2600\""));
    }

    @Test
    public void keepsEscapedBackslash() {
        // 连续两个反斜杠再跟 u 是“字面反斜杠 + u”，不能被当成转义。
        String source = "\"\\\\u0041\"";
        assertEquals(source, UnicodeEscapePreprocess.rewrite(source));
    }

    @Test
    public void ignoresComments() {
        String source = "// " + ESCAPE + "0041\n/* " + ESCAPE + "0042 */int a = 1;";
        assertEquals(source, UnicodeEscapePreprocess.rewrite(source));
    }

    @Test
    public void leavesSourceWithoutEscapeUntouched() {
        String source = "int a = 1; String s = \"普通字符串\";";
        assertSame(source, UnicodeEscapePreprocess.rewrite(source));
    }

    @Test
    public void handlesCharLiteral() {
        assertEquals("'A'", UnicodeEscapePreprocess.rewrite("'" + ESCAPE + "0041'"));
    }

    @Test
    public void toleratesUnterminatedLiteral() {
        String rewritten = UnicodeEscapePreprocess.rewrite("String s = \"" + ESCAPE + "0041");
        assertTrue(rewritten.startsWith("String s = \"A"));
    }

    @Test
    public void ignoresInvalidHex() {
        String source = "\"" + ESCAPE + "ZZZZ\"";
        assertEquals(source, UnicodeEscapePreprocess.rewrite(source));
    }

    @Test
    public void acceptsRepeatedU() {
        assertEquals("\"A\"", UnicodeEscapePreprocess.rewrite("\"" + ESCAPE + "uu0041\""));
    }
}
