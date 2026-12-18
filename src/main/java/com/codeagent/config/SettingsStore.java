package com.codeagent.config;

import com.codeagent.util.Json;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** settings.json：MCP 与 Hook 的声明式配置。读不到就用空配置，不猜。 */
@Component
public class SettingsStore {

    private final AppProps props;

    public SettingsStore(AppProps props) {
        this.props = props;
    }

    public Path userSettings() {
        return Path.of(props.getHome(), "settings.json");
    }

    public Path projectSettings(Path workspace) {
        return workspace.resolve(".codeagent/settings.json");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> read(Path file) {
        try {
            if (file == null || !Files.exists(file)) {
                return new LinkedHashMap<>();
            }
            Object o = Json.read(Files.readString(file));
            return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /** 写入用户级 settings.json 的某个段（原子替换），供模型配置等界面管理使用。 */
    public synchronized void updateUserSection(String key, Map<String, Object> value) {
        Path file = userSettings();
        Map<String, Object> all = read(file);
        all.put(key, value);
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, Json.write(all));
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            throw new IllegalStateException("写入 " + file + " 失败：" + e.getMessage(), e);
        }
    }

    /** 项目级覆盖用户级（同名 key 整体覆盖，不做深合并，避免歧义）。 */
    public Map<String, Object> merged(Path workspace) {
        Map<String, Object> out = new LinkedHashMap<>(read(userSettings()));
        out.putAll(read(projectSettings(workspace)));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> section(Path workspace, String key) {
        Object o = merged(workspace).get(key);
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> hookRules(Path workspace, String eventName) {
        Object hooks = merged(workspace).get("hooks");
        if (!(hooks instanceof List<?> l)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : l) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> rule = (Map<String, Object>) m;
                if (eventName.equalsIgnoreCase(String.valueOf(rule.get("event")))) {
                    out.add(rule);
                }
            }
        }
        return out;
    }
}