package io.github.nameof.schemaloom.dialect;

import cn.hutool.core.util.StrUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 标识符处理（引用 / 剥引号 / 切分 / 末段 / 大小写策略）的<b>唯一</b>落点。
 *
 * <p>此前这套逻辑散落在 4 处且互不知情：{@code AbstractDialect#quote} 与
 * {@code #lastIdentifier}、{@code SqlServerDialect#unquoteQualifiedName/#segments/#lastSegment}、
 * {@code DatabaseConnectionInfo#normalizeIdentifier/#uppercasesIdentifiers}。
 * 方言能力知识（引号字符、大小写策略）因此被硬编码在连接配置类里，而 SQL Server 自带的
 * 那套「先剥引号再切分」会把引号内点号的保护在切分前就销毁。本类把三维度能力收敛为
 * 构造参数，方言只负责声明，不再各自实现。</p>
 *
 * <p><b>为什么不直接用 Hutool 的 split</b>：实测 {@code StrUtil.split("db..t", '.', true, true)}
 * 返回 {@code [db, t]}、{@code StrUtil.split("db..", '.', true, true)} 返回 {@code [db]} ——
 * 即使显式要求保留空段也会丢弃。而 {@code 库..表} 的空模式段本身就是有语义的（SQL Server 用它
 * 表达「该库的默认模式」），空段丢失会让 {@code db..t} 退化成 {@code db.t}、语义从
 * 「库的默认 schema 的表」变成「db 库里名为 t 的 schema」。故切分必须手写。</p>
 *
 * <p><b>顺序至关重要</b>：切分必须<b>先按原文切、再逐段剥引号</b>。若反过来先剥引号再切分，
 * {@code "a.b"."t"} 会先变成 {@code a.b.t} 再切成 3 段，把「名为 a.b 的 schema 下的表 t」
 * 错认成「a 库 b schema 下的 t」——这正是 E11 记录的缺陷。</p>
 */
public final class Identifiers {

    /** 输出引用时使用的左/右引号；同时也是一组可识别的输入引用对。 */
    private final char openChar;
    private final char closeChar;
    private final boolean uppercases;
    /** 解析时额外接受的引用对（SQL Server 的 {@code [ ]} 与双引号并存）。 */
    private final List<char[]> extraPairs;

    /**
     * @param openChar   输出引用符左半（SQL Server 用 {@code "}，与其原有行为一致）
     * @param closeChar  输出引用符右半
     * @param uppercases 未加引号的标识符是否按大写存储（DB2 / 达梦 / Oracle 为 true）
     */
    public Identifiers(char openChar, char closeChar, boolean uppercases) {
        this(openChar, closeChar, uppercases, new ArrayList<char[]>());
    }

    /**
     * @param extraPairs 解析时额外接受的引用对，形如 {@code new char[]{'[', ']'}}；
     *                   仅影响解析，不影响输出引用形态
     */
    public Identifiers(char openChar, char closeChar, boolean uppercases, List<char[]> extraPairs) {
        this.openChar = openChar;
        this.closeChar = closeChar;
        this.uppercases = uppercases;
        this.extraPairs = extraPairs == null ? new ArrayList<char[]>() : extraPairs;
    }

    /** 未加引号标识符按大写存储的方言：DB2 / 达梦 / Oracle。 */
    public boolean uppercases() { return uppercases; }

    /** 引用单个标识符，并把标识符内部的引用符按标准方式双写转义。 */
    public String quote(String raw) {
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("identifier is blank");
        String escaped = raw.replace(String.valueOf(closeChar), closeChar + String.valueOf(closeChar));
        return openChar + escaped + closeChar;
    }

    /**
     * 剥掉最外层的引用符并还原内部转义；未加引用符时原样返回。
     * <p>只处理「整体被引用」的形态，混合形态（{@code a."b"}）不在此处理，避免猜测语义。</p>
     */
    public String unquote(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            String inner = value.substring(1, value.length() - 1);
            if (first == openChar && last == closeChar)
                return inner.replace(String.valueOf(closeChar) + closeChar, String.valueOf(closeChar));
            for (char[] pair : extraPairs)
                if (first == pair[0] && last == pair[1])
                    return inner.replace(String.valueOf(pair[1]) + pair[1], String.valueOf(pair[1]));
        }
        return value;
    }

    /**
     * 按点号切分限定名，<b>保留空段</b>，且<b>引号内的点号不切</b>。
     *
     * <p>例：{@code "a.b"."t"} → {@code [a.b, t]}；{@code db..t} → {@code [db, "", t]}；
     * {@code [db].[dbo].[t]} → {@code [db, dbo, t]}。</p>
     */
    public List<String> split(String qualified) {
        List<String> segments = new ArrayList<String>();
        if (qualified == null) return segments;
        int start = 0;
        char closing = 0;   // 0 表示当前不在引用内
        for (int i = 0; i < qualified.length(); i++) {
            char c = qualified.charAt(i);
            if (closing != 0) {
                // 引号内：只有与当前开引号配对的闭引号才可能结束引用，且需排除双写转义
                if (c == closing) {
                    if (i + 1 < qualified.length() && qualified.charAt(i + 1) == closing) { i++; continue; }
                    closing = 0;
                }
                continue;
            }
            char close = openClose(c);
            if (close != 0) {
                closing = close;
            } else if (c == '.') {
                segments.add(unquote(qualified.substring(start, i)));
                start = i + 1;
            }
        }
        segments.add(unquote(qualified.substring(start)));
        return segments;
    }

    /** 给定字符若是某个可识别引用符的左半，返回其右半；否则返回 0。 */
    private char openClose(char c) {
        if (c == openChar) return closeChar;
        for (char[] pair : extraPairs) if (c == pair[0]) return pair[1];
        return 0;
    }

    /**
     * 取最后一段，<b>保留原文的引用符</b>（不剥引号）；全为空段时返回 {@code null}。
     *
     * <p>与 {@link #lastSegment} 的区别是用途：需要把结果<b>直接拼进 SQL</b> 时必须用本方法，
     * 否则 {@code quote()} 已加好的引号会被剥掉、产出 {@code RENAME TO new} 这种标识符未引用的
     * 危险 SQL（表名含点号/关键字时直接语法错误或对象错位）。
     * {@link #lastSegment} 用于「需要裸名字做比较或作为参数绑定」的场景。</p>
     *
     * <p>例：{@code "a.b"."c.d"} → {@code "c.d"}；{@code db..t} → {@code t}。</p>
     */
    public String lastRawSegment(String qualified) {
        if (qualified == null) return null;
        List<String> raw = splitRaw(qualified);
        for (int i = raw.size() - 1; i >= 0; i--)
            if (StrUtil.isNotBlank(unquote(raw.get(i)))) return raw.get(i).trim();
        return null;
    }

    /**
     * 与 {@link #split} 相同地切分，但<b>保留每段原文的引用符</b>（不剥引号）。
     * 供需要把分段原样拼回 SQL 的场合使用。
     */
    public List<String> splitRaw(String qualified) {
        List<String> segments = new ArrayList<String>();
        if (qualified == null) return segments;
        int start = 0;
        char closing = 0;
        for (int i = 0; i < qualified.length(); i++) {
            char c = qualified.charAt(i);
            if (closing != 0) {
                if (c == closing) {
                    if (i + 1 < qualified.length() && qualified.charAt(i + 1) == closing) { i++; continue; }
                    closing = 0;
                }
                continue;
            }
            char close = openClose(c);
            if (close != 0) {
                closing = close;
            } else if (c == '.') {
                segments.add(qualified.substring(start, i).trim());
                start = i + 1;
            }
        }
        segments.add(qualified.substring(start).trim());
        return segments;
    }

    /**
     * 取限定名的最后一段（已剥引号），跳过引号内点号；全为空段时返回 {@code null}。
     *
     * <p>例：{@code "SCHEMA"."USER_INFO"} → {@code USER_INFO}；{@code "a.b"."c"} → {@code c}。</p>
     */
    public String lastSegment(String qualified) {
        if (qualified == null) return null;
        List<String> segments = split(qualified);
        for (int i = segments.size() - 1; i >= 0; i--)
            if (StrUtil.isNotBlank(segments.get(i))) return segments.get(i);
        return null;
    }

    /**
     * 输入层规范化：把调用方传入的原始名字转成「库里实际存储的形态」。
     * <ul>
     *   <li>加了引用符：剥引号后<b>原样保留</b>大小写——这是精确命中大小写敏感对象的逃生口；</li>
     *   <li>未加引用符：按方言大小写策略转换（DB2 / 达梦 / Oracle 转大写）。</li>
     * </ul>
     */
    public String normalize(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            boolean quoted = (first == openChar && last == closeChar);
            for (char[] pair : extraPairs) if (first == pair[0] && last == pair[1]) quoted = true;
            if (quoted) {
                String unquoted = unquote(trimmed);
                if (StrUtil.isNotBlank(unquoted)) return unquoted;
            }
        }
        return uppercases ? trimmed.toUpperCase(Locale.ENGLISH) : trimmed;
    }

}
