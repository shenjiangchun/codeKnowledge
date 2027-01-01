package com.huawei.hisi.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DataSourceConfigTest {

    @AfterEach
    void restore() {
        DataSourceConfig.PROJECT_DIR = "";
    }

    @Test
    void invalidProjectDirIsTreatedAsUnconfigured() {
        DataSourceConfig cfg = new DataSourceConfig();
        cfg.setProjectDir("'D:\\codeknowledge'");
        assertThat(DataSourceConfig.PROJECT_DIR).isEmpty();
        cfg.setProjectDir("D:/codeknowledge");
        assertThat(DataSourceConfig.PROJECT_DIR).isEqualTo("D:/codeknowledge");
    }
}
