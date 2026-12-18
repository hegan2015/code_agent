package com.codeagent.llm;

import com.codeagent.config.AppProps;
import com.codeagent.config.SettingsStore;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型目录。默认只有本地确定性 stub（免 key）。
 * 真实模型在 settings.json 的 models 段声明，密钥只从仓库外文件或环境变量读，绝不入库。
 */
@Component
public class ModelCatalog {

    /** 虚拟模型名：按轮解析为便宜或强模型，不落 settings。 */
    public static final String AUTO = "auto";

    private final AppProps props;
    private final SettingsStore settings;
    private final com.codeagent.context.PricingTable pricing;
    private final StubChatModel stub = new StubChatModel();

    public ModelCatalog(AppProps props, SettingsStore settings, com.codeagent.context.PricingTable pricing) {
        this.props = props;
        this.settings = settings;
        this.pricing = pricing;
    }

    public Path keyDir() {
        return Path.of(System.getProperty("user.home"), ".config", "code-agent");
    }

    public ChatModel get(String name) {
        if (name == null || name.isBlank() || "local-stub".equals(name)) {
            return stub;
        }
        if (AUTO.equals(name)) {
            throw new IllegalArgumentException("auto 是虚拟模型，需按轮解析（当前模式/子代理类型），不能直接取实例");
        }
        Map<String, Object> def = definition(name);
        if (def == null) {
            throw new IllegalArgumentException("未知模型：" + name + "。可用：" + names()
                    + "。真实模型需在 " + settings.userSettings() + " 的 models 段声明。");
        }
        String baseUrl = String.valueOf(def.getOrDefault("base_url", ""));
        if (baseUrl.isBlank()) {
            throw new IllegalArgumentException("模型 " + name + " 缺 base_url");
        }
        String key = readKey(name, def);
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("模型 " + name + " 未取到密钥。请把密钥写入 "
                    + keyDir().resolve(name + ".key") + "（chmod 600，仓库外），或设置环境变量 "
                    + def.getOrDefault("api_key_env", "CODEAGENT_API_KEY") + "。密钥不入仓库、不回显。");
        }
        int window = def.get("context_window") instanceof Number n ? n.intValue() : 128_000;
        boolean vision = Boolean.TRUE.equals(def.get("vision"));
        String cacheStyle = String.valueOf(def.getOrDefault("cache_style", "auto"));
        String effort = String.valueOf(def.getOrDefault("reasoning_effort", "")).trim();
        if (effort.isBlank()) {
            Object global = settings.section(Path.of(props.getWorkspace()), "reasoning").get("effort");
            effort = global instanceof String g ? g.trim() : "";
        }
        return new OpenAiCompatChatModel(name, baseUrl, key, window, vision, cacheStyle, effort);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> definition(String name) {
        Map<String, Object> models = settings.section(Path.of(props.getWorkspace()), "models");
        Object o = models.get(name);
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private String readKey(String name, Map<String, Object> def) {
        String env = String.valueOf(def.getOrDefault("api_key_env", "CODEAGENT_API_KEY"));
        String fromEnv = System.getenv(env);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv.trim();
        }
        Path f = keyDir().resolve(name + ".key");
        try {
            return Files.exists(f) ? Files.readString(f).trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** auto 路由的强模型：配置的默认模型；空则退回本地桩。 */
    public String strongDefault() {
        String m = props.getModel();
        return m == null || m.isBlank() ? "local-stub" : m;
    }

    /**
     * 机械任务（摘要压缩）用的最便宜已配 Key 模型；没有可选项时返回 null，调用方保持原模型。
     * describe() 已按输入+输出单价升序排列，取第一个可用的即可。
     */
    public String cheapModel() {
        for (Map<String, Object> d : describe()) {
            if (Boolean.TRUE.equals(d.get("key_configured"))) {
                return String.valueOf(d.get("name"));
            }
        }
        return null;
    }

    /**
     * 规划/探索用能力档模型：显式 strong-model 配置优先；否则取已配 Key 的最高单价模型。
     * 单价只作能力代理（贵的一般更强），显式配置可覆盖；都没配时退回默认模型。
     */
    public String strongModel() {
        String explicit = props.getStrongModel();
        if (explicit != null && !explicit.isBlank() && names().contains(explicit)) {
            return explicit;
        }
        /* 显式配置了未知模型名时不整轮报错，退回按单价自动选择 */
        String best = null;
        double bestPrice = -1;
        for (Map<String, Object> d : describe()) {
            if (!Boolean.TRUE.equals(d.get("key_configured"))) {
                continue;
            }
            if (!(d.get("input_price") instanceof Number in)) {
                continue;
            }
            double p = in.doubleValue()
                    + (d.get("output_price") instanceof Number out ? out.doubleValue() : 0d);
            if (p > bestPrice) {
                bestPrice = p;
                best = String.valueOf(d.get("name"));
            }
        }
        return best != null ? best : strongDefault();
    }

    /** 合法模型名（含 auto 虚拟模型）。 */
    public boolean known(String name) {
        return AUTO.equals(name) || names().contains(name);
    }

    public List<String> names() {
        List<String> out = new ArrayList<>();
        out.add("local-stub");
        out.addAll(settings.section(Path.of(props.getWorkspace()), "models").keySet());
        return out;
    }

    /** 界面目录：只列用户自定义模型，内置 local-stub 仅作内部默认与验收兜底，不对外展示。 */
    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : settings.section(Path.of(props.getWorkspace()), "models").keySet()) {
            Map<String, Object> def = definition(n);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", n);
            m.put("kind", "OpenAI 兼容远程模型");
            m.put("base_url", def.getOrDefault("base_url", ""));
            m.put("api_key_env", def.getOrDefault("api_key_env", "CODEAGENT_API_KEY"));
            m.put("context_window", def.get("context_window"));
            m.put("vision", Boolean.TRUE.equals(def.get("vision")));
            m.put("cache_style", def.getOrDefault("cache_style", "auto"));
            m.put("measured_usage", true);
            com.codeagent.context.PricingTable.Lookup l = pricing.lookup(n);
            if (l.price() != null) {
                m.put("input_price", l.price().input());
                m.put("output_price", l.price().output());
                m.put("price_currency", l.currency());
            }
            m.put("key_configured", readKey(n, def) != null);
            out.add(m);
        }
        /* 设置面板与模型选择器统一按便宜到贵：输入+输出单价之和；无单价的排最后，同价保持声明顺序。 */
        out.sort(java.util.Comparator.comparing((Map<String, Object> m) -> {
            com.codeagent.context.PricingTable.Lookup l = pricing.lookup(String.valueOf(m.get("name")));
            return l.price() == null ? null : l.price().input().add(l.price().output());
        }, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> userModels() {
        Object o = settings.read(settings.userSettings()).get("models");
        return o instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    private static final java.util.regex.Pattern NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final java.util.regex.Pattern ENV = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** 新增/更新自定义模型（写用户级 settings.json）。密钥不入界面，只声明环境变量名或落盘文件。 */
    public synchronized Map<String, Object> upsert(Map<String, Object> body) {
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("模型名需匹配 [A-Za-z0-9][A-Za-z0-9_-]{0,63}");
        }
        if ("local-stub".equals(name)) {
            throw new IllegalArgumentException("local-stub 为内置保留名，不可配置");
        }
        String baseUrl = String.valueOf(body.getOrDefault("base_url", "")).trim();
        if (!baseUrl.matches("https?://.+")) {
            throw new IllegalArgumentException("base_url 必填，且需为 http(s) 地址");
        }
        int window = body.get("context_window") instanceof Number n ? n.intValue() : 128_000;
        if (window < 1024 || window > 4_000_000) {
            throw new IllegalArgumentException("context_window 需在 1024~4000000 之间");
        }
        String env = String.valueOf(body.getOrDefault("api_key_env", "CODEAGENT_API_KEY")).trim();
        if (env.isBlank()) {
            env = "CODEAGENT_API_KEY";
        }
        if (!ENV.matcher(env).matches()) {
            throw new IllegalArgumentException("api_key_env 需为合法环境变量名");
        }
        String cacheStyle = String.valueOf(body.getOrDefault("cache_style", "auto")).trim();
        if (cacheStyle.isBlank()) {
            cacheStyle = "auto";
        }
        if (!"auto".equals(cacheStyle) && !"anthropic".equals(cacheStyle) && !"gemini".equals(cacheStyle)) {
            throw new IllegalArgumentException("cache_style 仅支持 auto / anthropic / gemini");
        }
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("base_url", baseUrl);
        def.put("context_window", window);
        def.put("vision", Boolean.TRUE.equals(body.get("vision")));
        def.put("api_key_env", env);
        def.put("cache_style", cacheStyle);
        Map<String, Object> models = userModels();
        models.put(name, def);
        settings.updateUserSection("models", models);
        return describe().stream().filter(m -> name.equals(m.get("name"))).findFirst().orElseThrow();
    }

    public synchronized void delete(String name) {
        Map<String, Object> models = userModels();
        if (models.remove(name) == null) {
            throw new IllegalArgumentException("模型不存在：" + name);
        }
        settings.updateUserSection("models", models);
    }
}