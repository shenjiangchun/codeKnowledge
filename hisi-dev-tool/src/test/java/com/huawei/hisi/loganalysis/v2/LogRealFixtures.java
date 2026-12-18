package com.huawei.hisi.loganalysis.v2;

/**
 * 2026-12-14 真机评测用的真实日志（试用后端自己打出来的异常），原样作为单测夹具。
 * 原始材料在仓库外：ux_study/real/stacks.json 的第 0 段。
 */
final class LogRealFixtures {

    private LogRealFixtures() {
    }

    /** 日志首行：全局异常处理器的记录，带请求行 {@code POST /api/projects/scan-git-repos}。 */
    static final String LOG0_HEAD = """
            2026-12-14 19:00:36.371 [http-nio-8081-exec-2] ERROR c.h.h.config.GlobalExceptionHandler - [UnhandledException] POST /api/projects/scan-git-repos? | exType=org.springframework.web.HttpRequestMethodNotSupportedException | message=Request method 'POST' is not supported
            """;

    /** 异常栈：Spring 在 handler mapping 里抛的 HttpRequestMethodNotSupportedException，项目帧只有过滤链上的三个过滤器。 */
    static final String LOG0_STACK = """
            org.springframework.web.HttpRequestMethodNotSupportedException: Request method 'POST' is not supported
            \tat org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.handleNoMatch(RequestMappingInfoHandlerMapping.java:267)
            \tat org.springframework.web.servlet.handler.AbstractHandlerMethodMapping.lookupHandlerMethod(AbstractHandlerMethodMapping.java:441)
            \tat org.springframework.web.servlet.handler.AbstractHandlerMethodMapping.getHandlerInternal(AbstractHandlerMethodMapping.java:382)
            \tat org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.getHandlerInternal(RequestMappingInfoHandlerMapping.java:127)
            \tat org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.getHandlerInternal(RequestMappingInfoHandlerMapping.java:68)
            \tat org.springframework.web.servlet.handler.AbstractHandlerMapping.getHandler(AbstractHandlerMapping.java:509)
            \tat org.springframework.web.servlet.DispatcherServlet.getHandler(DispatcherServlet.java:1284)
            \tat org.springframework.web.servlet.DispatcherServlet.doDispatch(DispatcherServlet.java:1065)
            \tat org.springframework.web.servlet.DispatcherServlet.doService(DispatcherServlet.java:979)
            \tat org.springframework.web.servlet.FrameworkServlet.processRequest(FrameworkServlet.java:1014)
            \tat org.springframework.web.servlet.FrameworkServlet.doPost(FrameworkServlet.java:914)
            \tat jakarta.servlet.http.HttpServlet.service(HttpServlet.java:590)
            \tat org.springframework.web.servlet.FrameworkServlet.service(FrameworkServlet.java:885)
            \tat jakarta.servlet.http.HttpServlet.service(HttpServlet.java:658)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:193)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.apache.tomcat.websocket.server.WsFilter.doFilter(WsFilter.java:51)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.springframework.web.filter.CorsFilter.doFilterInternal(CorsFilter.java:91)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:101)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat com.huawei.hisi.config.OtlpLoopbackFilter.doFilterInternal(OtlpLoopbackFilter.java:28)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat com.huawei.hisi.config.McpEndpointFilter.doFilterInternal(McpEndpointFilter.java:82)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.springframework.web.filter.RequestContextFilter.doFilterInternal(RequestContextFilter.java:100)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.springframework.web.filter.FormContentFilter.doFilterInternal(FormContentFilter.java:93)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat com.huawei.hisi.config.JwtAuthFilter.doFilter(JwtAuthFilter.java:67)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.springframework.web.filter.ServerHttpObservationFilter.doFilterInternal(ServerHttpObservationFilter.java:110)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.springframework.web.filter.CharacterEncodingFilter.doFilterInternal(CharacterEncodingFilter.java:201)
            \tat org.springframework.web.filter.OncePerRequestFilter.doFilter(OncePerRequestFilter.java:116)
            \tat org.apache.catalina.core.ApplicationFilterChain.internalDoFilter(ApplicationFilterChain.java:162)
            \tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:138)
            \tat org.apache.catalina.core.StandardWrapperValve.invoke(StandardWrapperValve.java:165)
            \tat org.apache.catalina.core.StandardContextValve.invoke(StandardContextValve.java:88)
            \tat org.apache.catalina.authenticator.AuthenticatorBase.invoke(AuthenticatorBase.java:492)
            \tat org.apache.catalina.core.StandardHostValve.invoke(StandardHostValve.java:113)
            \tat org.apache.catalina.valves.ErrorReportValve.invoke(ErrorReportValve.java:83)
            \tat org.apache.catalina.core.StandardEngineValve.invoke(StandardEngineValve.java:72)
            \tat org.apache.catalina.core.connector.CoyoteAdapter.service(CoyoteAdapter.java:342)
            \tat org.apache.coyote.http11.Http11Processor.service(Http11Processor.java:399)
            \tat org.apache.coyote.AbstractProcessorLight.process(AbstractProcessorLight.java:63)
            \tat org.apache.tomcat.util.net.NioEndpoint$SocketProcessor.doRun(NioEndpoint.java:1797)
            \tat org.apache.tomcat.util.net.SocketProcessorBase.run(SocketProcessorBase.java:52)
            \tat org.apache.tomcat.util.threads.ThreadPoolExecutor.runWorker(ThreadPoolExecutor.java:973)
            \tat org.apache.tomcat.util.threads.ThreadPoolExecutor$Worker.run(ThreadPoolExecutor.java:491)
            \tat org.apache.tomcat.util.threads.TaskThread$WrappingRunnable.run(TaskThread.java:63)
            \tat java.base/java.lang.Thread.run(Thread.java:833)
            """;
}
