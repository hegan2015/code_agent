package com.codeagent.tool.builtin;

import com.codeagent.tool.Schemas;
import com.codeagent.tool.Tool;
import com.codeagent.tool.ToolContext;
import com.codeagent.tool.ToolResult;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 联网搜索：DuckDuckGo 免密钥兜底，失败回退 Bing。只读工具，deny/ask 规则照常生效。 */
@Component
public class WebSearchTool implements Tool {

    private record Hit(String title, String url, String snippet) {
    }

    private static final Pattern DDG_LINK = Pattern.compile(
            "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern DDG_SNIPPET = Pattern.compile(
            "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern BING_BLOCK = Pattern.compile(
            "<li class=\"b_algo\".*?<h2[^>]*><a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a></h2>"
                    + "(.*?)(?=<li class=\"b_algo\"|</ol>)",
            Pattern.DOTALL);
    private static final Pattern BING_SNIPPET = Pattern.compile("<p[^>]*>(.*?)</p>", Pattern.DOTALL);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Override
    public String name() {
        return "WebSearch";
    }

    @Override
    public Map<String, Object> spec() {
        return Schemas.spec(name(), "联网搜索网页，返回标题/链接/摘要。用于查文档、核实事实、找最新资料。",
                Schemas.props(
                        "query", Schemas.prop("string", "搜索词"),
                        "max_results", Schemas.prop("integer", "返回条数，1~10，默认 5")),
                List.of("query"));
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public long timeoutMs() {
        return 30_000;
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        if (!(args.get("query") instanceof String query) || query.isBlank()) {
            return ToolResult.fail("缺少参数 query（string）。示例：{\"query\":\"Spring Boot SSE 断线重连\"}");
        }
        int max = 5;
        if (args.get("max_results") instanceof Number n) {
            max = Math.max(1, Math.min(10, n.intValue()));
        }
        String enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8);
        List<String> errors = new ArrayList<>();
        List<Hit> hits = fetch("https://html.duckduckgo.com/html/?q=" + enc, true, errors);
        String provider = "duckduckgo";
        if (hits.isEmpty()) {
            hits = fetch("https://www.bing.com/search?q=" + enc + "&count=10", false, errors);
            provider = "bing";
        }
        if (hits.isEmpty()) {
            return ToolResult.fail("联网搜索失败（无结果或网络不可达）：" + String.join("；", errors));
        }
        StringBuilder sb = new StringBuilder();
        sb.append("搜索「").append(query.trim()).append("」· 来源 ").append(provider)
                .append(" · 共 ").append(hits.size()).append(" 条\n");
        int i = 1;
        for (Hit h : hits.subList(0, Math.min(max, hits.size()))) {
            sb.append('\n').append(i++).append(". ").append(h.title()).append('\n')
                    .append(h.url()).append('\n');
            if (!h.snippet().isBlank()) {
                sb.append(h.snippet()).append('\n');
            }
        }
        return ToolResult.ok(sb.toString());
    }

    private List<Hit> fetch(String url, boolean ddg, List<String> errors) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                errors.add(url + " → HTTP " + resp.statusCode());
                return List.of();
            }
            return ddg ? parseDdg(resp.body()) : parseBing(resp.body());
        } catch (Exception e) {
            errors.add(e.getClass().getSimpleName() + ": " + e.getMessage());
            return List.of();
        }
    }

    private List<Hit> parseDdg(String html) {
        List<Hit> out = new ArrayList<>();
        Matcher lm = DDG_LINK.matcher(html);
        Matcher sm = DDG_SNIPPET.matcher(html);
        while (lm.find()) {
            String url = realUrl(lm.group(1));
            if (url == null || !url.startsWith("http")) {
                continue;
            }
            String snippet = sm.find() ? clean(sm.group(1)) : "";
            out.add(new Hit(clean(lm.group(2)), url, snippet));
        }
        return out;
    }

    private List<Hit> parseBing(String html) {
        List<Hit> out = new ArrayList<>();
        Matcher bm = BING_BLOCK.matcher(html);
        while (bm.find()) {
            String url = bm.group(1);
            if (!url.startsWith("http")) {
                continue;
            }
            Matcher pm = BING_SNIPPET.matcher(bm.group(3));
            String snippet = pm.find() ? clean(pm.group(1)) : "";
            out.add(new Hit(clean(bm.group(2)), url, snippet));
        }
        return out;
    }

    /** DDG 结果链接是 /l/?uddg=<真实地址> 的跳转包装。 */
    private String realUrl(String href) {
        if (href.startsWith("//")) {
            href = "https:" + href;
        }
        int i = href.indexOf("uddg=");
        if (i >= 0) {
            String enc = href.substring(i + 5);
            int amp = enc.indexOf('&');
            if (amp >= 0) {
                enc = enc.substring(0, amp);
            }
            return URLDecoder.decode(enc, StandardCharsets.UTF_8);
        }
        return href;
    }

    private String clean(String html) {
        String text = html.replaceAll("<[^>]+>", "");
        text = text.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&nbsp;", " ").replace("&#39;", "'")
                .replace("&#x27;", "'").replace("&apos;", "'");
        Matcher m = Pattern.compile("&#(x?)([0-9a-fA-F]+);").matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int code = Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16);
            m.appendReplacement(sb, Matcher.quoteReplacement(String.valueOf((char) code)));
        }
        m.appendTail(sb);
        return sb.toString().replaceAll("\\s+", " ").trim();
    }
}