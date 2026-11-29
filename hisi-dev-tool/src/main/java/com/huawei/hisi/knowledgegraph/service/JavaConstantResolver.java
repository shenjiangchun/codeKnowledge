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

/**
 * 编译期字符串常量解析：把映射注解里的常量引用算成真实路径。
 *
 * <p>{@code @GetMapping(UserConstants.USER_URL)}、{@code @RequestMapping(PREFIX + "/users")}、
 * {@code @GetMapping({"/a", "/b"})}——之前这些会原样存成 {@code GET /UserConstants.USER_URL}，
 * 与前端 URI / 调用链入口永远对不上。本类按 Java 的编译期常量规则求值：
 *
 * <ol>
 *   <li>字面量、括号、强转原样穿透；</li>
 *   <li>{@code +} 拼接左右两侧分别求值（任一侧求不出 → 整体放弃，不返回半截值）；</li>
 *   <li>同文件内的 {@code static final String} 字段（含接口常量）；</li>
 *   <li>静态导入 {@code import static com.x.Routes.USER_URL;} 的裸名；</li>
 *   <li>带类名的引用 {@code Routes.USER_URL} / {@code Outer.Inner.CONST}（嵌套类）；</li>
 *   <li>数组 {@code {"/a","/b"}} 展开成多个值（映射注解的多路径写法）。</li>
 * </ol>
 *
 * <p>跨类查找靠 {@link RpcContractScanner.ContractIndex#GLOBAL_DECLARATIONS}（建图预扫时登记全部类声明），
 * 所以常量类定义在哪个文件都行。常量在依赖 jar 里、或初始值里有方法调用（非编译期常量）时求不出——
 * 返回空，调用方按原样文本回退，不猜。
 */
public final class JavaConstantResolver {

    private JavaConstantResolver() {
    }

    /** 单成员注解的路径值。 */
    public static List<String> resolveAnnotationPaths(AnnotationExpr annotation) {
        Expression value = null;
        if (annotation instanceof SingleMemberAnnotationExpr single) {
            value = single.getMemberValue();
        } else if (annotation instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                if (pair.getNameAsString().equals("value") || pair.getNameAsString().equals("path")) {
                    value = pair.getValue();
                    break;
                }
            }
        }
        return resolvePathValues(value);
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
            // 静态导入
            for (var imp : cu.getImports()) {
                if (!imp.isStatic()) continue;
                String fqn = imp.getNameAsString();
                if (!fqn.endsWith("." + name)) continue;
                owner = RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.get(
                        fqn.substring(0, fqn.length() - name.length() - 1));
                return owner == null ? null : findField(owner, name);
            }
            return null;
        }
        if (value instanceof FieldAccessExpr fa) {
            name = fa.getNameAsString();
            String ownerFqn = fqnOfScope(fa.getScope(), cu);
            if (ownerFqn == null) return null;
            owner = RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.get(ownerFqn);
            if (owner == null) owner = findInCu(cu, ownerFqn);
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

    /** 裸名：同文件内的 static final 字段 → 静态导入。 */
    private static String resolveBareName(String name, CompilationUnit cu, Set<String> visiting) {
        if (cu == null) return null;
        // 1) 同文件内任何一个类/接口声明的该名字段
        for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            String s = resolveField(c, name, visiting);
            if (s != null) return s;
        }
        // 2) 静态导入：import static com.x.Routes.USER_URL → 类 com.x.Routes 的 USER_URL
        for (var imp : cu.getImports()) {
            if (!imp.isStatic()) continue;
            String fqn = imp.getNameAsString();
            if (!fqn.endsWith("." + name)) continue;
            String owner = fqn.substring(0, fqn.length() - name.length() - 1);
            ClassOrInterfaceDeclaration decl = RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.get(owner);
            if (decl == null) continue;
            String s = resolveField(decl, name, visiting);
            if (s != null) return s;
        }
        return null;
    }

    /** 带类名：Routes.USER_URL / Outer.Inner.CONST。 */
    private static String resolveFieldAccess(FieldAccessExpr fa, CompilationUnit cu, Set<String> visiting) {
        if (cu == null) return null;
        String fieldName = fa.getNameAsString();
        String ownerFqn = fqnOfScope(fa.getScope(), cu);
        if (ownerFqn == null) return null;
        ClassOrInterfaceDeclaration decl = RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.get(ownerFqn);
        if (decl == null) {
            // 同文件里声明的类
            decl = findInCu(cu, ownerFqn);
        }
        return decl == null ? null : resolveField(decl, fieldName, visiting);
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

    /** 简单类名 → 全限定名：import 优先，其次同包且注册表里确认存在。 */
    private static String resolveTypeName(String simple, CompilationUnit cu) {
        Optional<String> imported = cu.getImports().stream()
                .filter(i -> !i.isStatic() && i.getName().getIdentifier().equals(simple))
                .map(i -> i.getNameAsString()).findFirst();
        if (imported.isPresent()) return imported.get();
        String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
        if (!pkg.isEmpty() && RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.containsKey(pkg + "." + simple)) {
            return pkg + "." + simple;
        }
        return null;
    }

    private static ClassOrInterfaceDeclaration findInCu(CompilationUnit cu, String fqn) {
        for (ClassOrInterfaceDeclaration c : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            if (RpcContractScanner.qualifiedName(cu, c).equals(fqn)) return c;
        }
        return null;
    }

    /** 类里该名字段的常量值：字段要在 {@code visiting} 防环范围内递归求初始值。 */
    private static String resolveField(ClassOrInterfaceDeclaration owner, String fieldName, Set<String> visiting) {
        VariableDeclarator v = findField(owner, fieldName);
        if (v == null) return null;
        String key = RpcContractScanner.qualifiedName(owner.findCompilationUnit().orElse(null), owner) + "." + fieldName;
        if (!visiting.add(key)) return null;   // 常量循环引用（非法 Java），防死循环
        try {
            if (v.getInitializer().isEmpty()) return null;
            // 只认 String 类型的字段（数值/其他类型不是路径）
            String type = v.getType().asString();
            if (!type.equals("String") && !type.equals("java.lang.String")) return null;
            return resolve(v.getInitializer().get(), owner.findCompilationUnit().orElse(null), visiting);
        } finally {
            visiting.remove(key);
        }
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
