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

    private final AppProps props;
    private final SettingsStore settings;
    private final StubChatModel stub = new StubChatModel();

    public ModelCatalog(AppProps props, SettingsStore settings) {
        this.props = props;
        this.settings = settings;
    }

    public Path keyDir() {
        return Path.of(System.getProperty("user.home"), ".config", "code-agent");
    }

    public ChatModel get(String name) {
        if (name == null || name.isBlank() || "local-stub".equals(name)) {
            return stub;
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
        return new OpenAiCompatChatModel(name, baseUrl, key, window, vision);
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

    public List<String> names() {
        List<String> out = new ArrayList<>();
        out.add("local-stub");
        out.addAll(settings.section(Path.of(props.getWorkspace()), "models").keySet());
        return out;
    }

    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : names()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", n);
            if ("local-stub".equals(n)) {
                m.put("kind", "本地确定性模型（非真实 LLM，免 key）");
                m.put("context_window", stub.contextWindow());
                m.put("vision", false);
                m.put("measured_usage", false);
            } else {
                Map<String, Object> def = definition(n);
                m.put("kind", "OpenAI 兼容远程模型");
                m.put("context_window", def.get("context_window"));
                m.put("vision", Boolean.TRUE.equals(def.get("vision")));
                m.put("measured_usage", true);
                m.put("key_configured", readKey(n, def) != null);
            }
            out.add(m);
        }
        return out;
    }
}