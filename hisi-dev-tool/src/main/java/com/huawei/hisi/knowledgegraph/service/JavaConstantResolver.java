package com.huawei.hisi.knowledgegraph.service;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 编译期字符串常量解析：把映射注解与 {@code @FeignClient} 注解里的常量引用算成真实值。
 *
 * <p>{@code @GetMapping(UserConstants.USER_URL)}、{@code @RequestMapping(PREFIX + "/users")}、
 * {@code @GetMapping({"/a", "/b"})}、{@code @FeignClient(name = CpmConstants.CPM_SERVICE_NAME, path = CpmConstants.CPM_CONTEXT_PATH)}——
 * 之前这些会原样存成常量引用文本，导致服务名分组与跨服务匹配失败。本类按 Java 的编译期常量规则求值：
 *
 * <ol>
 *   <li>字面量、括号、强转原样穿透；</li>
 *   <li>{@code +} 拼接左右两侧分别求值（任一侧求不出 → 整体放弃，不返回半截值）；</li>
 *   <li>同文件内的 {@code static final String} 字段（含接口常量与父类/父接口继承的常量）；</li>
 *   <li>静态导入 {@code import static com.x.Routes.USER_URL;} 与通配静态导入 {@code import static com.x.Routes.*;} 的裸名；</li>
 *   <li>带类名的引用 {@code Routes.USER_URL} / {@code Outer.Inner.CONST} / 全限定名 {@code com.x.Routes.USER_URL}；</li>
 *   <li>数组 {@code {"/a","/b"}} 展开成多个值（映射注解的多路径写法）。</li>
 * </ol>
 *
 * <p>跨类查找先查 {@link RpcContractScanner.ContractIndex#GLOBAL_DECLARATIONS}（建图预扫时登记全部类声明），
 * 查不到再通过外部声明加载器（{@link #setExternalDeclarationLoader}）从其他已建图项目的源文件现场加载。
 * 常量在依赖 jar 里、或初始值里有方法调用（非编译期常量）时求不出——返回空，调用方按原样文本回退，不猜。
 */
public final class JavaConstantResolver {

    /** 跨项目外部声明加载器（例如从 Neo4j 定位其他仓库的常量类源文件并解析）；建图串行，静态绑定。 */
    private static volatile Function<String, ClassOrInterfaceDeclaration> externalDeclarationLoader;

    private JavaConstantResolver() {
    }

    /** 绑定跨项目外部声明加载器（传 null 清除）。 */
    public static void setExternalDeclarationLoader(Function<String, ClassOrInterfaceDeclaration> loader) {
        externalDeclarationLoader = loader;
    }

    /** 映射注解的路径值（默认查 value / path）。 */
    public static List<String> resolveAnnotationPaths(AnnotationExpr annotation) {
        return resolveAnnotationValues(annotation, "value", "path");
    }

    /** 按指定属性名优先级（如 {@code "name", "value"} 或 {@code "path"}）解析注解常量值，返回 0..n 个真实值。 */
    public static List<String> resolveAnnotationValues(AnnotationExpr annotation, String... keys) {
        if (annotation == null) return List.of();
        Expression value = null;
        if (annotation instanceof SingleMemberAnnotationExpr single) {
            if (keys == null || keys.length == 0 || containsKey(keys, "value")) {
                value = single.getMemberValue();
            }
        } else if (annotation instanceof NormalAnnotationExpr normal) {
            if (keys != null) {
                outer:
                for (String key : keys) {
                    for (MemberValuePair pair : normal.getPairs()) {
                        if (pair.getNameAsString().equals(key)) {
                            value = pair.getValue();
                            break outer;
                        }
                    }
                }
            }
        }
        return resolvePathValues(value);
    }

    /** 按指定属性名解析单个编译期字符串常量；求不出返回 null。 */
    public static String resolveAnnotationString(AnnotationExpr annotation, String... keys) {
        List<String> values = resolveAnnotationValues(annotation, keys);
        return values.isEmpty() ? null : values.get(0);
    }

    private static boolean containsKey(String[] keys, String target) {
        for (String k : keys) {
            if (target.equals(k)) return true;
        }
        return false;
    }

    /** 把注解值表达式解析成 0..n 个真实路径；求不出返回空列表。 */
    public static List<String> resolvePathValues(Expression value) {
        if (value == null) return List.of();
        CompilationUnit cu = value.findCompilationUnit().orElse(null);
        // 字段初始值本身是数组（String[] CONST = {"/a","/b"}）：注解里引用它也要展开成多个路径
        VariableDeclarator arrayField = fieldOf(value, cu);
        if (arrayField != null && arrayField.getInitializer().isPresent()
                && arrayField.getInitializer().get() instanceof ArrayInitializerExpr arr) {
            List<String> out = new ArrayList<>();
            for (Expression e : arr.getValues()) {
                String s = resolve(e, cu, new HashSet<>());
                if (s == null) return List.of();
                out.add(s);
            }
            return out;
        }
        if (value instanceof ArrayInitializerExpr array) {
            List<String> out = new ArrayList<>();
            for (Expression e : array.getValues()) {
                String s = resolve(e, e.findCompilationUnit().orElse(null), new HashSet<>());
                if (s == null) return List.of();   // 数组里有一个求不出，整组放弃（不返回半截）
                out.add(s);
            }
            return out;
        }
        String s = resolve(value, cu, new HashSet<>());
        return s == null ? List.of() : List.of(s);
    }

    /** 表达式是「引用某个字段」时，找出那个字段声明（数组常量展开用）；不是字段引用返回 null。 */
    private static VariableDeclarator fieldOf(Expression value, CompilationUnit cu) {
        String name;
        ClassOrInterfaceDeclaration owner = null;
        if (value instanceof NameExpr n) {
            name = n.getNameAsString();
            if (cu == null) return null;
            for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
                VariableDeclarator f = findField(c, name);
                if (f != null) return f;
            }
            // 静态导入（精确与通配）
            for (var imp : cu.getImports()) {
                if (!imp.isStatic()) continue;
                String fqn = imp.getNameAsString();
                if (imp.isAsterisk()) {
                    owner = lookupDeclaration(fqn, cu);
                    VariableDeclarator f = findField(owner, name);
                    if (f != null) return f;
                } else if (fqn.endsWith("." + name)) {
                    owner = lookupDeclaration(fqn.substring(0, fqn.length() - name.length() - 1), cu);
                    VariableDeclarator f = findField(owner, name);
                    if (f != null) return f;
                }
            }
            return null;
        }
        if (value instanceof FieldAccessExpr fa) {
            name = fa.getNameAsString();
            owner = resolveScopeDeclaration(fa.getScope(), cu);
            return owner == null ? null : findField(owner, name);
        }
        return null;
    }

    /** 表达式 → 编译期字符串常量；求不出返回 null。 */
    public static String resolve(Expression e, CompilationUnit cu, Set<String> visiting) {
        if (e == null) return null;
        if (e instanceof StringLiteralExpr s) return s.getValue();
        if (e instanceof EnclosedExpr enclosed) return resolve(enclosed.getInner(), cu, visiting);
        if (e instanceof CastExpr cast) return resolve(cast.getExpression(), cu, visiting);
        if (e instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.PLUS) {
            return resolve(unary.getExpression(), cu, visiting);
        }
        if (e instanceof BinaryExpr be && be.getOperator() == BinaryExpr.Operator.PLUS) {
            String left = resolve(be.getLeft(), cu, visiting);
            if (left == null) return null;
            String right = resolve(be.getRight(), cu, visiting);
            if (right == null) return null;
            return left + right;
        }
        if (e instanceof NameExpr name) return resolveBareName(name.getNameAsString(), cu, visiting);
        if (e instanceof FieldAccessExpr fa) return resolveFieldAccess(fa, cu, visiting);
        return null;
    }

    /** 裸名：同文件内的 static final 字段（含继承）→ 静态导入（精确 + 通配）。 */
    private static String resolveBareName(String name, CompilationUnit cu, Set<String> visiting) {
        if (cu == null) return null;
        // 1) 同文件内任何一个类/接口声明（或继承）的该名字段
        for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            String s = resolveField(c, name, visiting);
            if (s != null) return s;
        }
        // 2) 静态导入：import static com.x.Routes.USER_URL 或 import static com.x.Routes.*
        for (var imp : cu.getImports()) {
            if (!imp.isStatic()) continue;
            String fqn = imp.getNameAsString();
            String owner;
            if (imp.isAsterisk()) {
                owner = fqn;
            } else if (fqn.endsWith("." + name)) {
                owner = fqn.substring(0, fqn.length() - name.length() - 1);
            } else {
                continue;
            }
            ClassOrInterfaceDeclaration decl = lookupDeclaration(owner, cu);
            if (decl == null) continue;
            String s = resolveField(decl, name, visiting);
            if (s != null) return s;
        }
        return null;
    }

    /** 带类名：Routes.USER_URL / Outer.Inner.CONST / com.x.Routes.USER_URL。 */
    private static String resolveFieldAccess(FieldAccessExpr fa, CompilationUnit cu, Set<String> visiting) {
        if (cu == null) return null;
        String fieldName = fa.getNameAsString();
        ClassOrInterfaceDeclaration decl = resolveScopeDeclaration(fa.getScope(), cu);
        return decl == null ? null : resolveField(decl, fieldName, visiting);
    }

    /** 把 scope 表达式解析成类声明：支持简单名、嵌套类、通配 import、同包类以及全限定名。 */
    private static ClassOrInterfaceDeclaration resolveScopeDeclaration(Expression scope, CompilationUnit cu) {
        String ownerFqn = fqnOfScope(scope, cu);
        if (ownerFqn != null) {
            ClassOrInterfaceDeclaration decl = lookupDeclaration(ownerFqn, cu);
            if (decl != null) return decl;
        }
        // 通配导入 / 同包外部类：如 import com.x.constant.*; 引用 CpmConstants.SVC 或 CpmConstants.Inner.SVC
        List<String> candidates = candidateFqnsOfScope(scope, cu);
        for (String candidate : candidates) {
            ClassOrInterfaceDeclaration decl = lookupDeclaration(candidate, cu);
            if (decl != null) return decl;
        }
        // 全限定名引用：com.hisilicon.cpm.CpmConstants.CPM_SERVICE_NAME
        if (scope instanceof FieldAccessExpr) {
            String raw = scope.toString().replaceAll("\\s+", "");
            if (raw.contains(".")) {
                ClassOrInterfaceDeclaration decl = lookupDeclaration(raw, cu);
                if (decl != null) return decl;
            }
        }
        return null;
    }

    /** scope 表达式（NameExpr / 嵌套 FieldAccessExpr）→ 类全限定名。 */
    private static String fqnOfScope(Expression scope, CompilationUnit cu) {
        if (scope instanceof NameExpr base) return resolveTypeName(base.getNameAsString(), cu);
        if (scope instanceof FieldAccessExpr nested) {
            String outer = fqnOfScope(nested.getScope(), cu);
            return outer == null ? null : outer + "." + nested.getNameAsString();
        }
        return null;
    }

    /** 简单类名 → 精确 import 或同包（且注册表里已知）的全限定名。 */
    private static String resolveTypeName(String simple, CompilationUnit cu) {
        Optional<String> imported = cu.getImports().stream()
                .filter(i -> !i.isStatic() && !i.isAsterisk() && i.getName().getIdentifier().equals(simple))
                .map(i -> i.getNameAsString()).findFirst();
        if (imported.isPresent()) return imported.get();
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        if (!pkg.isEmpty() && RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.containsKey(pkg + "." + simple)) {
            return pkg + "." + simple;
        }
        return null;
    }

    /** 枚举通配 import 与同包下的候选全限定名（当简单名尚未进入 GLOBAL_DECLARATIONS 时触发外部加载）。 */
    private static List<String> candidateFqnsOfScope(Expression scope, CompilationUnit cu) {
        List<String> parts = new ArrayList<>();
        Expression cur = scope;
        while (cur instanceof FieldAccessExpr fa) {
            parts.add(0, fa.getNameAsString());
            cur = fa.getScope();
        }
        if (!(cur instanceof NameExpr base)) return List.of();
        parts.add(0, base.getNameAsString());
        String suffix = String.join(".", parts);

        List<String> candidates = new ArrayList<>();
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        if (!pkg.isEmpty()) {
            candidates.add(pkg + "." + suffix);
        } else {
            candidates.add(suffix);
        }
        for (var imp : cu.getImports()) {
            if (!imp.isStatic() && imp.isAsterisk()) {
                candidates.add(imp.getNameAsString() + "." + suffix);
            }
        }
        return candidates;
    }

    /** 查找类声明：GLOBAL_DECLARATIONS → 当前编译单元 → 跨项目外部声明加载器。 */
    private static ClassOrInterfaceDeclaration lookupDeclaration(String fqn, CompilationUnit cu) {
        if (fqn == null || fqn.isBlank()) return null;
        ClassOrInterfaceDeclaration decl = RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.get(fqn);
        if (decl != null) return decl;
        if (cu != null) {
            decl = findInCu(cu, fqn);
            if (decl != null) return decl;
        }
        Function<String, ClassOrInterfaceDeclaration> loader = externalDeclarationLoader;
        if (loader != null) {
            try {
                return loader.apply(fqn);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private static ClassOrInterfaceDeclaration findInCu(CompilationUnit cu, String fqn) {
        for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            if (RpcContractScanner.qualifiedName(cu, c).equals(fqn)) return c;
        }
        return null;
    }

    /** 类里该名字段的常量值（含父接口/父类继承的常量）：字段要在 {@code visiting} 防环范围内递归求初始值。 */
    private static String resolveField(ClassOrInterfaceDeclaration owner, String fieldName, Set<String> visiting) {
        return resolveField(owner, fieldName, visiting, new HashSet<>());
    }

    private static String resolveField(ClassOrInterfaceDeclaration owner, String fieldName,
                                       Set<String> visiting, Set<String> visitedTypes) {
        if (owner == null) return null;
        CompilationUnit ownerCu = owner.findCompilationUnit().orElse(null);
        String ownerFqn = ownerCu == null ? owner.getNameAsString() : RpcContractScanner.qualifiedName(ownerCu, owner);
        if (!visitedTypes.add(ownerFqn)) return null;

        VariableDeclarator v = findField(owner, fieldName);
        if (v != null) {
            String key = ownerFqn + "." + fieldName;
            if (!visiting.add(key)) return null;   // 常量循环引用（非法 Java），防死循环
            try {
                if (v.getInitializer().isEmpty()) return null;
                // 只认 String 类型的字段（数值/其他类型不是路径或服务名）
                String type = v.getType().asString();
                if (!type.equals("String") && !type.equals("java.lang.String")) return null;
                return resolve(v.getInitializer().get(), ownerCu, visiting);
            } finally {
                visiting.remove(key);
            }
        }
        // 沿父类/父接口链继续找继承来的常量（如 CpmConstants extends BaseConstants）
        if (ownerCu != null) {
            for (var parent : owner.getExtendedTypes()) {
                ClassOrInterfaceDeclaration parentDecl = resolveTypeDeclaration(parent.getNameAsString(), ownerCu);
                String s = resolveField(parentDecl, fieldName, visiting, visitedTypes);
                if (s != null) return s;
            }
            for (var parent : owner.getImplementedTypes()) {
                ClassOrInterfaceDeclaration parentDecl = resolveTypeDeclaration(parent.getNameAsString(), ownerCu);
                String s = resolveField(parentDecl, fieldName, visiting, visitedTypes);
                if (s != null) return s;
            }
        }
        return null;
    }

    private static ClassOrInterfaceDeclaration resolveTypeDeclaration(String simple, CompilationUnit cu) {
        String fqn = resolveTypeName(simple, cu);
        if (fqn != null) {
            ClassOrInterfaceDeclaration d = lookupDeclaration(fqn, cu);
            if (d != null) return d;
        }
        for (String candidate : candidateFqnsOfScope(new NameExpr(simple), cu)) {
            ClassOrInterfaceDeclaration d = lookupDeclaration(candidate, cu);
            if (d != null) return d;
        }
        return null;
    }

    private static VariableDeclarator findField(ClassOrInterfaceDeclaration owner, String fieldName) {
        if (owner == null) return null;
        for (FieldDeclaration field : owner.getFields()) {
            for (VariableDeclarator v : field.getVariables()) {
                if (v.getNameAsString().equals(fieldName)) return v;
            }
        }
        return null;
    }
}
