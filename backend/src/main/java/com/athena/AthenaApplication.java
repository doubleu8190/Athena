package com.athena;

import com.athena.config.AthenaProperties;

import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Arrays;
import java.util.stream.Stream;

/** Athena 企业级 Agent 平台后端应用入口。 */
@SpringBootApplication
@EnableConfigurationProperties(AthenaProperties.class)
@ConfigurationPropertiesScan("com.athena.config.properties")
public class AthenaApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(AthenaApplication.class);
        boolean cliMode = isCliMode(args);
        String[] effectiveArgs = args;

        if (cliMode) {
            // 离线运维 CLI 模式：禁止启动内嵌 Tomcat，并强制关闭全部后台异步 Worker
            app.setWebApplicationType(WebApplicationType.NONE);
            app.setBannerMode(Banner.Mode.OFF);
            effectiveArgs =
                    Stream.concat(
                                    Arrays.stream(args),
                                    Stream.of(
                                            "--athena.workers.graph.enabled=false",
                                            "--athena.workers.knowledge.enabled=false",
                                            "--athena.workers.maintenance.enabled=false",
                                            "--athena.workers.tool-effect-reconciliation.enabled=false"))
                            .toArray(String[]::new);
        }

        ConfigurableApplicationContext context = app.run(effectiveArgs);
        if (cliMode) {
            // 触发 ExitCodeGenerator（OpsCliRunner）并按执行结果返回对应退出码
            int exitCode = SpringApplication.exit(context);
            System.exit(exitCode);
        }
    }

    /** 检测命令行参数是否包含 --athena.cli=<subcommand> 标志。 */
    static boolean isCliMode(String[] args) {
        if (args == null) {
            return false;
        }
        return Arrays.stream(args)
                .anyMatch(arg ->
                        arg != null
                                && arg.startsWith("--athena.cli=")
                                && arg.length() > "--athena.cli=".length());
    }
}
