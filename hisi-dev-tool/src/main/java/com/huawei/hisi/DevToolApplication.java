package com.huawei.hisi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Java LLM API Demo 主应用类
 *
 * @author Java LLM API Demo
 */
@SpringBootApplication
@EnableCaching
@EnableScheduling
public class DevToolApplication {

    public static void main(String[] args) {
        // 设置页保存的配置落在 ~/.hisi-devtool/application.yml：把它挂进 Spring 的配置位置，
        // 否则保存成功了重启也不生效，设置页就成了「写了但没用」（2026-12-16 角色复测发现）。
        // 挂为 additional-location：优先级高于 jar 内的 application.yml，低于命令行/环境变量，不抢部署层的配置。
        Path userConfig = Paths.get(System.getProperty("user.home", ""), ".hisi-devtool", "application.yml");
        if (Files.isRegularFile(userConfig)) {
            String location = userConfig.toUri().toString();
            String existing = System.getProperty("spring.config.additional-location", "");
            if (existing.isBlank()) {
                System.setProperty("spring.config.additional-location", location);
            } else if (!existing.contains(location)) {
                System.setProperty("spring.config.additional-location", existing + "," + location);
            }
        }
        SpringApplication.run(DevToolApplication.class, args);
    }

}
