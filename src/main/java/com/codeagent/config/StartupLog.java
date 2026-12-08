package com.codeagent.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/** 启动摘要：出问题时先能确认「这次进程到底用了什么配置、工作区是不是 git」。 */
@Component
public class StartupLog implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupLog.class);

    private final AppProps props;
    private final Environment env;

    public StartupLog(AppProps props, Environment env) {
        this.props = props;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) {
        String port = env.getProperty("local.server.port", env.getProperty("server.port", "8104"));
        boolean repo = Files.isDirectory(Path.of(props.getWorkspace(), ".git"));
        log.info("startup port={} home={} workspace={} model={} max_rounds={} context_window={} headless={} mode={}"
                        + " max_subagents={} max_worktrees={} git_repo={} log_level={}",
                port, props.getHome(), props.getWorkspace(), props.getModel(), props.getMaxRounds(),
                props.getContextWindow(), props.isHeadless(), props.getDefaultMode(),
                props.getMaxSubagents(), props.getMaxWorktrees(), repo,
                env.getProperty("codeagent.log.level", "INFO"));
    }
}
