package com.codeagent;

import com.codeagent.config.AppProps;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** CodeAgent 服务启动入口：提前解析 home 与日志级别参数，再交给 Spring Boot 启动。 */
@SpringBootApplication
@EnableConfigurationProperties(AppProps.class)
public class CodeAgentApplication {

    public static void main(String[] args) {
        // logback 早于 Spring 绑定属性，先把 home 提成系统属性，日志才能落到实例自己的目录
        for (String a : args) {
            if (a.startsWith("--codeagent.home=")) {
                System.setProperty("codeagent.home", a.substring("--codeagent.home=".length()));
            } else if (a.startsWith("--codeagent.log.level=")) {
                System.setProperty("codeagent.log.level", a.substring("--codeagent.log.level=".length()));
            }
        }
        String home = pick(System.getProperty("codeagent.home"), "CODEAGENT_HOME");
        if (home != null) {
            System.setProperty("codeagent.home", home);
        }
        String level = pick(System.getProperty("codeagent.log.level"), "CODEAGENT_LOG_LEVEL");
        if (level != null) {
            System.setProperty("codeagent.log.level", level);
        }
        SpringApplication.run(CodeAgentApplication.class, args);
    }

    private static String pick(String fromArgs, String envKey) {
        if (fromArgs != null && !fromArgs.isBlank()) {
            return fromArgs;
        }
        String env = System.getenv(envKey);
        return env == null || env.isBlank() ? null : env.trim();
    }
}
