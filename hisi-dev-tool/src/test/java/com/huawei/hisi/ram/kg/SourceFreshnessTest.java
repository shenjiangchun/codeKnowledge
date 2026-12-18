package com.huawei.hisi.ram.kg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 图谱里记着的类，在仓库当前的源码里还在不在（2026-12-14 真机实测：真实图库 18% 的入口属于已删除的类）。
 * 用临时目录搭一个小仓库做夹具。
 */
@DisplayName("SourceFreshness 按源码判断类是否还存在")
class SourceFreshnessTest {

    @TempDir
    Path repo;

    private Path write(String relative, String body) throws IOException {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, body, StandardCharsets.UTF_8);
        return file;
    }

    private void buildRepo() throws IOException {
        write("app/src/main/java/com/x/web/OrderController.java", "package com.x.web; class OrderController {}");
        write("app/src/main/java/com/x/web/Outer.java", "package com.x.web; class Outer { class Inner {} }");
        write("app/src/main/java/com/x/pkg/build/InBuildPkg.java", "package com.x.pkg.build; class InBuildPkg {}");
        write("app/src/main/kotlin/com/x/svc/BigService.kt", "package com.x.svc\nclass BigService\n");
        write("lib/src/main/java/com/x/lib/Util.java", "package com.x.lib; class Util {}");
        // 这些都不算主源码
        write("app/src/test/java/com/x/web/Fake.java", "package com.x.web; class Fake {}");
        write("app/src/testFixtures/java/com/x/web/Fixture.java", "package com.x.web; class Fixture {}");
        write("app/target/generated-sources/com/x/Gen.java", "package com.x; class Gen {}");
        write("app/build/generated/com/x/Generated.java", "package com.x; class Generated {}");
        write("tools/node_modules/pkg/A.java", "package pkg; class A {}");
        write("app/src/main/resources/static/index.html", "<html></html>");
    }

    @Test
    @DisplayName("主源码里的类算存在（含嵌套类、Kotlin、多个模块）；已删除的、只在 test 里的、构建产物里的算不存在")
    void presentAndMissingClasses() throws IOException {
        buildRepo();

        SourceFreshness.Result result = SourceFreshness.check(repo, List.of(
                "com.x.web.OrderController",
                "com.x.web.GoneController",
                "com.x.web.Outer$Inner",
                "com.x.web.Outer$1",
                "com.x.web.Outer.Inner",
                "com.x.svc.BigService",
                "com.x.lib.Util",
                "com.x.web.Fake",
                "com.x.Gen",
                "com.x.Generated",
                "com.x.A",
                "a.b.OrderController",
                "com.x.web.OrderController"));

        assertThat(result.present()).containsExactly(
                "com.x.web.OrderController", "com.x.web.Outer$Inner", "com.x.web.Outer$1", "com.x.web.Outer.Inner",
                "com.x.svc.BigService", "com.x.lib.Util");
        assertThat(result.missing()).containsExactly(
                "com.x.web.GoneController", "com.x.web.Fake", "com.x.Gen", "com.x.Generated", "com.x.A",
                "a.b.OrderController");
        assertThat(result.presentCount()).isEqualTo(6);
        assertThat(result.missingCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("索引记下每个主源码文件的模块、包和语言；包名里带 build 的不算构建产物")
    void indexKnowsModulesPackagesAndLanguages() throws IOException {
        buildRepo();

        SourceFreshness.Index index = SourceFreshness.index(repo);

        assertThat(index.isEmpty()).isFalse();
        // OrderController、Outer、InBuildPkg、BigService.kt、Util：test 与 testFixtures 源集、target、build、node_modules 下的都不算
        assertThat(index.sources()).hasSize(5);
        SourceFreshness.SourceFile order = index.sources().stream()
                .filter(s -> s.path().getFileName().toString().equals("OrderController.java")).findFirst().orElseThrow();
        assertThat(order.module()).isEqualTo("app/src/main");
        assertThat(order.pkg()).isEqualTo("com.x.web");
        assertThat(order.kotlin()).isFalse();
        SourceFreshness.SourceFile kotlin = index.sources().stream()
                .filter(SourceFreshness.SourceFile::kotlin).findFirst().orElseThrow();
        assertThat(kotlin.pkg()).isEqualTo("com.x.svc");
        assertThat(kotlin.module()).isEqualTo("app/src/main");
        assertThat(index.exists("com.x.pkg.build.InBuildPkg")).as("包名叫 build 也要认").isTrue();
    }

    @Test
    @DisplayName("路径不可读、不是 Java / Kotlin 仓库：索引为空，不能当成「类都不存在」")
    void unreadableOrNonJvmRepoGivesEmptyIndex() throws IOException {
        assertThat(SourceFreshness.index(null).isEmpty()).isTrue();
        assertThat(SourceFreshness.index(repo.resolve("nope")).isEmpty()).isTrue();

        write("pkg/__init__.py", "");

        SourceFreshness.Index index = SourceFreshness.index(repo);
        assertThat(index.isEmpty()).isTrue();
        assertThat(index.exists("x.Y")).isFalse();
    }

    @Test
    @DisplayName("空类名跳过；null 清单不出错")
    void blankNamesAreSkipped() throws IOException {
        buildRepo();

        SourceFreshness.Result result = SourceFreshness.check(repo, java.util.Arrays.asList(null, " ", "com.x.lib.Util"));

        assertThat(result.present()).containsExactly("com.x.lib.Util");
        assertThat(result.missing()).isEmpty();
        assertThat(SourceFreshness.check(repo, null).presentCount()).isZero();
    }
}
