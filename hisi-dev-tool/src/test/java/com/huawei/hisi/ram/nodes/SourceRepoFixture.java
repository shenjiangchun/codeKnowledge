package com.huawei.hisi.ram.nodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 测试用的小仓库（临时目录里搭）：两个模块，Java 与 Kotlin 都有，带几个直接持有仓库的控制器。
 * {@link ProjectFactsScannerTest} 和 {@link ProjectOverviewNodeFreshnessTest} 共用。
 */
final class SourceRepoFixture {

    private SourceRepoFixture() {
    }

    /** BigService.kt 的行数，要超过「最大的类」的门槛。 */
    static final int BIG_SERVICE_LINES = 320;

    static Path build(Path root) throws IOException {
        write(root, "app/src/main/java/com/x/web/OrderController.java", """
                package com.x.web;

                @RestController
                public class OrderController {
                    private final OrderRepository orderRepository;
                    private final OrderService orderService;

                    public OrderController(OrderRepository orderRepository, OrderService orderService) {
                        this.orderRepository = orderRepository;
                        this.orderService = orderService;
                    }
                }
                """);
        write(root, "app/src/main/java/com/x/web/GoodsController.java", """
                package com.x.web;

                public record GoodsController(EntityManager em, GoodsService service) {
                }
                """);
        write(root, "app/src/main/java/com/x/web/CleanController.java", """
                package com.x.web;

                @RestController
                public class CleanController {
                    private final CleanService cleanService;
                }
                """);
        write(root, "app/src/main/java/com/x/web/AnnotatedEndpoint.java", """
                package com.x.web;

                @RestController
                public class AnnotatedEndpoint {
                    private final JdbcTemplate jdbc;
                }
                """);
        // 不是控制器：即使持有仓库也不算
        write(root, "app/src/main/java/com/x/web/OrderService.java", """
                package com.x.web;

                public class OrderService {
                    private final OrderRepository orderRepository;
                    private final OrderMapper orderMapper;
                }
                """);
        write(root, "app/src/main/java/com/x/web/Outer.java", """
                package com.x.web;

                public class Outer {
                    public class Inner {
                    }
                }
                """);
        StringBuilder big = new StringBuilder("package com.x.svc\n\nclass BigController(private val repo: RepoRepository) {\n");
        for (int i = 0; i < BIG_SERVICE_LINES - 4; i++) {
            big.append("    // 填充到足够多的行数，让它成为仓库里最大的类\n");
        }
        big.append("}\n");
        write(root, "lib/src/main/kotlin/com/x/svc/BigController.kt", big.toString());
        // 只在 test 源集里的控制器不算主源码
        write(root, "app/src/test/java/com/x/web/TestController.java", """
                package com.x.web;

                public class TestController {
                    private final OrderRepository orderRepository;
                }
                """);
        return root;
    }

    private static void write(Path root, String relative, String body) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, body, StandardCharsets.UTF_8);
    }
}
