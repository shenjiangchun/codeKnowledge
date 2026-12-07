package com.huawei.hisi.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * 端点门卫比对路径用的「路由眼里」的路径。
 *
 * <p>Spring MVC 的路由与拦截器匹配的是解析后的路径：去掉 context path 与路径参数（{@code ;x=1}），路径段做百分号解码。
 * 门卫若拿 {@code getRequestURI()} 原样比对，{@code /mcp;x=1}、{@code /m%63p} 这类写法照样路由到 {@code /mcp}，
 * 却不过闸（v6.0 T2.2 真机实测）。这里用框架同一个解析器取每个路径段匹配用的值再拼回去，并且比路由再宽一点：
 * 忽略空段与末尾斜杠，{@code .}、{@code ..} 段按标准点段解析（上游代理规范化后再转发也是这个结果）——
 * 多判无害，只是把本会落到 404 的请求也按端点请求裁决；漏判才是问题。</p>
 */
final class RoutePaths {

    private RoutePaths() {
    }

    /** 应用内的路径（不含 context path），各段为解码、去参数后的值，以 {@code /} 分隔；根路径是空串。 */
    static String of(HttpServletRequest request) {
        StringBuilder path = new StringBuilder();
        for (PathContainer.Element element : ServletRequestPathUtils.parse(request).pathWithinApplication().elements()) {
            if (!(element instanceof PathContainer.PathSegment segment)) {
                continue;
            }
            String value = segment.valueToMatch();
            if (value.isEmpty() || ".".equals(value)) {
                continue;
            }
            if ("..".equals(value)) {
                dropLastSegment(path);
            } else {
                path.append('/').append(value);
            }
        }
        return path.toString();
    }

    /** 去掉最后一段；已经在根上就不动。 */
    private static void dropLastSegment(StringBuilder path) {
        int separator = path.lastIndexOf("/");
        if (separator >= 0) {
            path.setLength(separator);
        }
    }
}
