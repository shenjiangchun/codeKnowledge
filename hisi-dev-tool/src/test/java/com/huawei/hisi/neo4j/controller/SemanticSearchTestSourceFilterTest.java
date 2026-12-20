package com.huawei.hisi.neo4j.controller;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 最终轮 #15：语义搜索默认不混入测试方法——src/test/ 下的源码，路径分隔符两种写法都认。 */
class SemanticSearchTestSourceFilterTest {

    @Test
    void sourcesUnderSrcTestAreRecognisedUnderEitherSeparator() {
        assertTrue(SemanticSearchController.isTestSource("C:/proj/src/test/java/com/x/RoomServiceTest.java"));
        assertTrue(SemanticSearchController.isTestSource("C:\\proj\\module\\src\\test\\java\\RoomServiceTest.java"));
        assertTrue(SemanticSearchController.isTestSource("src/test/java/RoomServiceTest.java"));

        assertFalse(SemanticSearchController.isTestSource("src/main/java/RoomService.java"));
        assertFalse(SemanticSearchController.isTestSource("src/testjava/typo/RoomService.java"), "不是 src/test/ 目录");
        assertFalse(SemanticSearchController.isTestSource(""));
        assertFalse(SemanticSearchController.isTestSource(null));
    }
}
