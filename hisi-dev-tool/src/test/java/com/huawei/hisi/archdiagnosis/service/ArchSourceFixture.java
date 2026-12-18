package com.huawei.hisi.archdiagnosis.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 测试用的小仓库（临时目录里搭）：几个控制器（有的直接依赖仓库 / 驱动，有的没有）、三个互相依赖的包、
 * 两个超大类。{@link SourceArchitectureScannerTest}、{@link ArchSourceFindingsTest}、
 * {@link ArchDiagnosisReportServiceSourceTest} 共用。
 */
final class ArchSourceFixture {

    private ArchSourceFixture() {
    }

    /** HugeService 的行数（超过 1500 行的阈值，不到两倍）。 */
    static final long HUGE_SERVICE_LINES = 1600;
    /** ManyMethods 的方法数（正好到 60 的阈值）。 */
    static final int MANY_METHODS = 60;

    static Path build(Path root) throws IOException {
        write(root, "src/main/java/com/x/web/OrderController.java", """
                package com.x.web;

                import com.x.repo.OrderMapper;
                import com.x.repo.OrderRepository;
                import com.x.service.OrderService;
                import jakarta.persistence.EntityManager;
                import javax.sql.DataSource;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class OrderController {
                    private final OrderRepository repository;
                    private final OrderService service;
                    private JdbcTemplate jdbc;

                    public OrderController(OrderRepository repository, OrderService service) {
                        this.repository = repository;
                        this.service = service;
                    }

                    public String find(Long id, EntityManager em) {
                        return String.valueOf(id);
                    }

                    public void load() {
                        DataSource ds = null;
                        OrderMapper mapper = null;
                    }
                }
                """);
        write(root, "src/main/java/com/x/web/CleanController.java", """
                package com.x.web;

                import com.x.service.OrderService;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class CleanController {
                    private final OrderService orderService;

                    public CleanController(OrderService orderService) {
                        this.orderService = orderService;
                    }
                }
                """);
        // 字段名叫 repository，类型其实是服务：不看字段名，不算违规
        write(root, "src/main/java/com/x/web/NamedButCleanController.java", """
                package com.x.web;

                import com.x.service.OrderService;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class NamedButCleanController {
                    private final OrderService userRepository;
                    private final OrderService jdbcTemplate;
                }
                """);
        // 类名不带 Controller，但标了（全限定写法的）@RestController；Neo4jClient 靠简单名认
        write(root, "src/main/java/com/x/web/AnnotatedEndpoint.java", """
                package com.x.web;

                import org.springframework.data.neo4j.core.Neo4jClient;

                @org.springframework.web.bind.annotation.RestController
                public class AnnotatedEndpoint {
                    private final Neo4jClient neo4j;
                }
                """);
        // 不是控制器：持有仓库也不算
        write(root, "src/main/java/com/x/service/OrderService.java", """
                package com.x.service;

                import com.x.repo.OrderRepository;

                public class OrderService {
                    private final OrderRepository repository;
                }
                """);
        write(root, "src/main/java/com/x/repo/OrderRepository.java", """
                package com.x.repo;

                public interface OrderRepository {
                }
                """);
        write(root, "src/main/java/com/x/repo/OrderMapper.java", """
                package com.x.repo;

                public interface OrderMapper {
                }
                """);
        // 三个包互相依赖：a → b → c → a
        write(root, "src/main/java/com/x/a/A1.java", """
                package com.x.a;

                import com.x.b.B1;

                public class A1 {
                    private B1 b;
                }
                """);
        write(root, "src/main/java/com/x/b/B1.java", """
                package com.x.b;

                import com.x.c.C1;

                public class B1 {
                    private C1 c;
                }
                """);
        write(root, "src/main/java/com/x/c/C1.java", """
                package com.x.c;

                import com.x.a.A2;

                public class C1 {
                    private A2 a;
                }
                """);
        // A2 静态调用 C1：和 C1 构成类级循环
        write(root, "src/main/java/com/x/a/A2.java", """
                package com.x.a;

                import com.x.c.C1;

                public class A2 {
                    public static int twice(int n) {
                        return C1.helper(n) * 2;
                    }
                }
                """);
        // 两个同名类：只按简单名对不上是哪一个
        write(root, "src/main/java/com/x/p/Same.java", "package com.x.p; public class Same {}\n");
        write(root, "src/main/java/com/x/q/Same.java", "package com.x.q; public class Same {}\n");
        // 测试源集里的类不算主源码
        write(root, "src/test/java/com/x/web/TestOnlyController.java", """
                package com.x.web;

                import com.x.repo.OrderRepository;

                @RestController
                public class TestOnlyController {
                    private final OrderRepository repository;
                }
                """);

        StringBuilder huge = new StringBuilder("package com.x.big;\n\npublic class HugeService {\n");
        for (int i = 0; i < 10; i++) {
            huge.append("    // filler line ").append(i).append('\n');
        }
        huge.append("}\n");
        while (huge.toString().lines().count() < HUGE_SERVICE_LINES) {
            huge.insert(huge.length() - 2, "    // padding\n");
        }
        write(root, "src/main/java/com/x/big/HugeService.java", huge.toString());

        StringBuilder many = new StringBuilder("package com.x.big;\n\npublic class ManyMethods {\n");
        for (int i = 0; i < MANY_METHODS; i++) {
            many.append("    int m").append(i).append("() { return ").append(i).append("; }\n");
        }
        many.append("}\n");
        write(root, "src/main/java/com/x/big/ManyMethods.java", many.toString());
        return root;
    }

    static void write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
