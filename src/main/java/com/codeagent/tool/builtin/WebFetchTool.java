package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 网页正文抓取：拉取 http/https 页面并清洗为纯文本（标题+URL+正文），超长显式截断告知。只读工具。 */
@Component
public class WebFetchTool implements Tool {

    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern DROP_BLOCK = Pattern.compile(
            "<(script|style|noscript|svg)\\b[^>]*>.*?(?:</\\1\\s*>|$)",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMENT = Pattern.compile("<!--.*?(?:-->|$)", Pattern.DOTALL);
    private static final Pattern BLOCK_BREAK = Pattern.compile(
            "</?(?:p|div|br|li|ul|ol|h[1-6]|tr|table|section|article|header|footer|nav|aside"
                    + "|blockquote|pre|hr)\\b[^>]*>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUM_ENTITY = Pattern.compile("&#(x?)([0-9a-fA-F]{1,7});");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Override
    public String name() {
        return "WebFetch";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "抓取网页并提取正文纯文本（去脚本/样式/标签），返回标题+URL+正文。仅支持 http/https 与文本类内容。",
                Schemas.props(
                        "url", Schemas.prop("string", "要抓取的页面地址，仅 http/https"),
                        "max_chars", Schemas.prop("integer", "正文字符上限，默认 20000，范围 1000~100000，越界自动收敛")),
                List.of("url"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public long timeoutMs() {
        return 30_000;
    }

    /** 覆盖宿主上限：max_chars 钳制上界 100000 + 标题/URL/截断告知等附加文本余量。 */
    @Override
    public int resultLimit() {
        return 120_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        if (!(args.get("url") instanceof String url) || url.isBlank()) {
            return ToolResult.fail("缺少参数 url（string）。示例：{\"url\":\"https://example.com/doc\"}");
        }
        url = url.trim();
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return ToolResult.fail("url 解析失败：" + e.getMessage() + "。请提供合法的 http/https 绝对地址。");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null) {
            return ToolResult.fail("不支持的 url：" + url + "。仅支持 http/https 绝对地址（含 host），本地开发预览可用 http://localhost:端口。");
        }
        int maxChars = 20_000;
        if (args.get("max_chars") instanceof Number n) {
            maxChars = Math.max(1000, Math.min(100_000, n.intValue()));
        }
        HttpResponse<String> resp;
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,application/json,text/plain,"
                            + "application/xml;q=0.9,*/*;q=0.5")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .GET().build();
            resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            return ToolResult.fail("抓取失败：" + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "。请检查 url 是否可达（服务是否启动、地址/端口是否正确）后重试。");
        }
        if (resp.statusCode() != 200) {
            return ToolResult.fail("抓取失败：HTTP " + resp.statusCode() + "（" + url + "）。请确认地址正确或换用其他来源。");
        }
        String contentType = resp.headers().firstValue("Content-Type").orElse("").toLowerCase();
        if (!contentType.isBlank() && !isTextType(contentType)) {
            return ToolResult.fail("不支持的内容类型：" + contentType + "（" + url
                    + "）。本工具仅处理文本类内容（html/json/plain/xml），无法解析二进制（图片/PDF/压缩包等），请换用对应工具或文本页面。");
        }
        String raw = resp.body() == null ? "" : resp.body();
        String title = "";
        Matcher tm = TITLE.matcher(raw);
        if (tm.find()) {
            title = unescape(tm.group(1).replaceAll("<[^>]+>", "")).replaceAll("\\s+", " ").trim();
        }
        String body = clean(raw);
        StringBuilder sb = new StringBuilder();
        sb.append("标题：").append(title.isBlank() ? "（无标题）" : title).append('\n')
                .append("URL：").append(url).append("\n\n");
        if (body.length() > maxChars) {
            int total = body.length();
            sb.append(body, 0, maxChars)
                    .append("\n\n[正文已截断：清洗后共 ").append(total).append(" 字符，本次仅返回前 ").append(maxChars)
                    .append(" 字符，剩余 ").append(total - maxChars).append(" 字符未返回。");
            if (maxChars < 100_000) {
                sb.append("可增大 max_chars（上限 100000）重新抓取以获取更多；");
            } else {
                sb.append("已达 max_chars 上限 100000，无法一次取全；");
            }
            sb.append("若需分段获取余量，请改抓更具体的子页面/章节 URL]");
            return new ToolResult(true, sb.toString()).truncated();
        }
        sb.append(body);
        return ToolResult.ok(sb.toString());
    }

    /** 文本系判定：html/xhtml/json/plain/xml 及其 +json/+xml 派生类型。 */
    private boolean isTextType(String ct) {
        return ct.contains("text/html") || ct.contains("application/xhtml")
                || ct.contains("text/plain") || ct.contains("text/")
                || ct.contains("json") || ct.contains("xml");
    }

    /** 去 script/style/noscript/svg 块与注释，块级标签换行，去余标签、反转义实体、折叠空白。 */
    private String clean(String html) {
        String text = DROP_BLOCK.matcher(html).replaceAll("");
        text = COMMENT.matcher(text).replaceAll("");
        text = BLOCK_BREAK.matcher(text).replaceAll("\n");
        text = text.replaceAll("<[^>]+>", "");
        text = unescape(text);
        text = text.replaceAll("[ \\t\\x0B\\f\\r]+", " ");
        text = text.replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n");
        return text.trim();
    }

    /** 实体反转义：常见命名实体 + 十进制/十六进制数字实体（按码点还原）。 */
    private String unescape(String text) {
        text = text.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&nbsp;", " ").replace("&apos;", "'")
                .replace("&#39;", "'").replace("&amp;", "&");
        Matcher m = NUM_ENTITY.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String rep;
            try {
                int code = Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16);
                rep = Character.isValidCodePoint(code) && code > 0 ? new String(Character.toChars(code)) : m.group();
            } catch (NumberFormatException e) {
                rep = m.group();
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}