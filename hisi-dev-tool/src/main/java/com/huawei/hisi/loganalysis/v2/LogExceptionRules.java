package com.huawei.hisi.loganalysis.v2;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 常见异常的确定性规则：异常类型一命中，就能直接给出故障模式、原因、修复建议和相关位置。
 *
 * <p>存在的理由（2026-12-14 真机实测）：模型的假设全部被评审否决之后，兜底报告拿「故障模式」去查一张固定的建议表，
 * 一次「POST 打到只支持 GET 的接口」被查成了「外部依赖：确认下游服务的地址」。异常类型本身已经把原因说清楚了，
 * 不需要模型，也不该再查表。
 *
 * <p>规则只做两件事：按异常名查规则；从异常消息里把参数名、请求方法、路径这类事实抠出来填进结论。
 * 抠不到的事实不编——消息里没有就不写。没命中任何规则时调用方要如实写「未能确定」，不许拿规则冒充结论。
 */
final class LogExceptionRules {

    private LogExceptionRules() {
    }

    /** 规则判定能用到的全部事实，都来自堆栈与日志原文。 */
    record Facts(String exceptionType, String exceptionFqcn, String exceptionMessage, String rawMessage,
                 String requestMethod, String requestPath, Map<String, Object> controller) {

        /** 请求的写法，如 {@code POST /api/x}；只知道其中一项时只写那一项，都不知道时为 null。 */
        String requestLabel() {
            // 外层的同名静态方法会被这个无参方法遮住，所以两参的叫 requestText
            return requestText(requestMethod, requestPath());
        }

        /** 给规则抠事实用的文本：异常自己的消息，加上日志原文（消息里没带类名前缀时，异常消息只能从原文里找）。 */
        private String haystack() {
            return (exceptionMessage == null ? "" : exceptionMessage + "\n")
                    + (rawMessage == null ? "" : rawMessage);
        }

        /** 给人看的异常消息：异常自己带的消息，没有时就用日志原文的首行。 */
        String messageForDisplay() {
            if (exceptionMessage != null) {
                return exceptionMessage;
            }
            if (rawMessage == null) {
                return null;
            }
            String first = rawMessage.strip().lines().findFirst().orElse("");
            return first.length() > 300 ? first.substring(0, 300) + "…" : first;
        }

        /** 日志里的请求在图谱里对应的控制器方法（类名.方法名），没有则为 null。 */
        String controllerRef() {
            if (controller == null) {
                return null;
            }
            String className = str(controller.get("className"));
            String methodName = str(controller.get("methodName"));
            return className == null || methodName == null ? null : className + "." + methodName;
        }
    }

    /** 一条规则命中的结果：故障模式、结论、原因与修复建议（键名与 v1 ReportNode 消费的一致）。 */
    record Match(String patternType, String conclusion, List<String> causes, List<Map<String, Object>> fixes) {
    }

    /** 从日志里解析出的请求：HTTP 方法与路径，任一都可能为空。 */
    record Request(String method, String path) {
    }

    private static final Pattern REQUEST_LINE = Pattern.compile(
            "(?<![\\w/])(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+(/[^\\s\"'<>|]*)");
    private static final Pattern SERVLET_METHOD = Pattern.compile(
            "FrameworkServlet\\.(doGet|doPost|doPut|doDelete|doPatch|doHead|doOptions)\\(");
    /** 堆栈首行「异常类名: 消息」。 */
    private static final Pattern EXCEPTION_LINE = Pattern.compile(
            "^\\s*([\\w.$]+(?:Exception|Error|Throwable)):\\s*(.*)$");
    private static final Pattern EXCEPTION_NAME = Pattern.compile(
            "(?<![\\w.$])([\\w.$]+(?:Exception|Error|Throwable))(?![\\w$])");
    /** 日志行里「| message=…」的写法（全局异常处理器打印的格式）。 */
    private static final Pattern MESSAGE_TAIL = Pattern.compile("\\bmessage=(.*)$");

    /**
     * 异常类型对应的故障模式；不在已知规则内时为空。
     * 兜底判定与规则结论用同一个入口，保证两边给出的故障模式名称一致。
     */
    static Optional<String> patternOf(Map<String, Object> parsedError, Object message) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("parsedError", parsedError);
        input.put("message", message);
        return match(factsOf(input)).map(Match::patternType);
    }

    /** 把节点输入（parsedError、message、stackTrace、requestControllerV2）整理成规则判定用的事实。 */
    @SuppressWarnings("unchecked")
    static Facts factsOf(Map<String, Object> input) {
        if (input == null) {
            return new Facts(null, null, null, null, null, null, null);
        }
        Map<String, Object> parsed = input.get("parsedError") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        String stackTrace = str(input.get("stackTrace"));
        if (stackTrace == null) {
            stackTrace = str(parsed.get("stackTrace"));
        }
        String message = str(parsed.get("fullMessage"));
        if (message == null) {
            message = str(input.get("message"));
        }
        String fqcn = exceptionFqcn(stackTrace, message);
        String simple = str(parsed.get("rootCauseException"));
        if (simple == null && fqcn != null) {
            simple = simpleName(fqcn);
        }
        if (simple != null) {
            simple = simpleName(simple);
        }
        String exceptionMessage = exceptionMessage(stackTrace, message);
        Request request = extractRequest(message, stackTrace);
        Map<String, Object> controller = input.get(LogKgEvidenceNodeV2.KEY_REQUEST_CONTROLLER) instanceof Map<?, ?> c
                ? (Map<String, Object>) c : null;
        return new Facts(simple, fqcn, exceptionMessage, message, request.method(), request.path(), controller);
    }

    /** 按异常类型匹配规则；没命中（或异常类型未知）时为空。 */
    static Optional<Match> match(Facts f) {
        if (f == null || f.exceptionType() == null || f.exceptionType().isBlank()) {
            return Optional.empty();
        }
        // 抠事实（参数名、请求方法）用「异常消息 + 日志原文」；写进结论给人看的只用异常自己的消息
        String msg = f.haystack().strip();
        String own = f.exceptionMessage() == null ? "" : f.exceptionMessage().strip();
        return switch (f.exceptionType()) {
            case "HttpRequestMethodNotSupportedException" -> Optional.of(methodNotSupported(f, msg));
            case "HttpMediaTypeNotSupportedException" -> Optional.of(mediaTypeUnsupported(f, msg));
            case "HttpMediaTypeNotAcceptableException" -> Optional.of(notAcceptable(f, msg));
            case "MethodArgumentTypeMismatchException" -> Optional.of(typeMismatch(f, msg));
            case "MissingServletRequestParameterException" ->
                    Optional.of(missingPart(f, msg, "请求参数", "Required request parameter '([^']+)'"));
            case "MissingRequestHeaderException" ->
                    Optional.of(missingPart(f, msg, "请求头", "Required request header '([^']+)'"));
            case "MissingPathVariableException" ->
                    Optional.of(missingPart(f, msg, "路径变量", "URI template variable '([^']+)'"));
            case "HttpMessageNotReadableException" -> Optional.of(bodyNotReadable(f, msg));
            case "NoResourceFoundException" -> Optional.of(resourceNotFound(f, msg));
            case "NoHandlerFoundException" -> Optional.of(handlerNotFound(f, msg));
            case "MethodArgumentNotValidException" -> Optional.of(validationFailed(f, msg, 0));
            // 只认 Spring 的参数绑定异常：java.net.BindException 是「端口被占」，全限定名对不上就不下结论
            case "BindException" -> f.exceptionFqcn() != null && f.exceptionFqcn().startsWith("org.springframework")
                    ? Optional.of(validationFailed(f, msg, 1)) : Optional.empty();
            case "ConstraintViolationException" -> Optional.of(validationFailed(f, msg, 2));
            case "NullPointerException" -> Optional.of(nullPointer(own));
            case "ClassCastException" -> Optional.of(classCast(own));
            case "NumberFormatException" -> Optional.of(numberFormat(msg));
            case "ArrayIndexOutOfBoundsException", "StringIndexOutOfBoundsException", "IndexOutOfBoundsException" ->
                    Optional.of(indexOutOfBounds(own));
            case "IllegalStateException" -> Optional.of(illegalState(own));
            case "IllegalArgumentException" -> Optional.of(illegalArgument(own));
            case "ArithmeticException" -> Optional.of(arithmetic(own));
            default -> Optional.empty();
        };
    }

    /** 相关位置：图谱里对上的控制器方法，其次是日志里的请求行；都没有时为空。 */
    static List<String> locationsOf(Facts f) {
        List<String> out = new ArrayList<>();
        if (f == null) {
            return out;
        }
        String controller = f.controllerRef();
        if (controller != null) {
            String declared = str(f.controller().get("httpMethod"));
            out.add("控制器方法 `" + controller + "`" + (declared == null ? "" : "（该路径声明的请求方法：" + declared + "）"));
        }
        String request = f.requestLabel();
        if (request != null) {
            out.add("请求 `" + request + "`" + (controller == null
                    ? "（没有项目路径或图谱里没有这个地址的入口，定位不到具体的控制器方法）" : ""));
        }
        return out;
    }

    // ─────────────────────────── 事实提取 ───────────────────────────

    /** 异常全限定名：优先取堆栈首行，其次取日志首行里的 exType= 或异常类名。 */
    static String exceptionFqcn(String stackTrace, String message) {
        String fromStack = firstLineGroup(stackTrace, 1);
        if (fromStack != null) {
            return fromStack;
        }
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher exType = Pattern.compile("\\bexType=([\\w.$]+)").matcher(message);
        if (exType.find()) {
            return exType.group(1);
        }
        Matcher named = EXCEPTION_NAME.matcher(message);
        return named.find() ? named.group(1) : null;
    }

    /** 异常自己的消息：优先取堆栈首行「类名: 消息」里冒号后面的部分，其次取日志行里 message= 后面的部分。 */
    static String exceptionMessage(String stackTrace, String message) {
        String fromStack = firstLineGroup(stackTrace, 2);
        if (fromStack != null) {
            return fromStack;
        }
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher tail = MESSAGE_TAIL.matcher(message.strip());
        if (tail.find()) {
            String s = tail.group(1).strip();
            return s.isEmpty() || "null".equals(s) ? null : s;
        }
        return firstLineGroup(message, 2);
    }

    /** 日志里的请求行（如 {@code POST /api/x}）；方法还会从 {@code FrameworkServlet.doXxx} 帧里补。 */
    static Request extractRequest(String message, String stackTrace) {
        String method = null;
        String path = null;
        if (message != null && !message.isBlank()) {
            Matcher m = REQUEST_LINE.matcher(message);
            if (m.find()) {
                method = m.group(1);
                path = cleanPath(m.group(2));
            }
        }
        // Spring 自带的两种「找不到」异常，请求的方法和路径就在消息里
        String exceptionMessage = exceptionMessage(stackTrace, message);
        if (path == null && exceptionMessage != null) {
            Matcher endpoint = Pattern.compile("No endpoint (\\w+) (\\S+?)\\.?\\s*$").matcher(exceptionMessage);
            if (endpoint.find()) {
                method = method == null ? endpoint.group(1) : method;
                path = cleanPath(endpoint.group(2));
            } else {
                Matcher resource = Pattern.compile("No static resource (.+?)\\.?\\s*$").matcher(exceptionMessage);
                if (resource.find()) {
                    path = "/" + resource.group(1).strip();
                }
            }
        }
        if (method == null && stackTrace != null && !stackTrace.isBlank()) {
            Matcher servlet = SERVLET_METHOD.matcher(stackTrace);
            if (servlet.find()) {
                method = servlet.group(1).toUpperCase(Locale.ROOT).replaceFirst("DO", "");
            }
        }
        return new Request(method, path);
    }

    /** 最深层异常的栈顶几帧（去掉行首空白与 at），给「未能确定根因」的报告如实列出。 */
    static List<String> topFrames(String stackTrace, int limit) {
        List<String> out = new ArrayList<>();
        if (stackTrace == null || stackTrace.isBlank()) {
            return out;
        }
        int deepest = 0;
        int block = 0;
        for (String line : stackTrace.split("\n")) {
            if (line.contains("Caused by:")) {
                block++;
                deepest = Math.max(deepest, block);
            }
        }
        block = 0;
        for (String line : stackTrace.split("\n")) {
            if (line.contains("Caused by:")) {
                block++;
                continue;
            }
            if (block != deepest) {
                continue;
            }
            String trimmed = line.strip();
            if (trimmed.startsWith("at ")) {
                out.add(trimmed.substring(3));
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    // ─────────────────────────── 各条规则 ───────────────────────────

    private static Match methodNotSupported(Facts f, String msg) {
        String method = firstGroup(msg, "Request method '([^']+)' is not supported");
        if (method == null) {
            method = f.requestMethod();
        }
        String declared = f.controller() == null ? null : str(f.controller().get("httpMethod"));
        String target = requestText(method, f.requestPath());
        StringBuilder conclusion = new StringBuilder("请求方法不支持 / 请求方法不匹配：");
        if (target == null) {
            conclusion.append("客户端用的请求方法与接口定义不一致");
        } else {
            conclusion.append("客户端用 ").append(target).append(" 访问了这个地址，但该地址没有 ")
                    .append(method == null ? "这种" : code(method)).append(" 的映射");
        }
        conclusion.append("，Spring MVC 在查找处理器时直接拒绝（HTTP 405），请求没有进入控制器方法");
        if (declared != null && !declared.isBlank()) {
            conclusion.append("；该接口声明的请求方法是 ").append(code(declared));
        }
        conclusion.append('。');
        String location = f.controllerRef();
        List<Map<String, Object>> fixes = new ArrayList<>();
        fixes.add(fix("P1", "核对调用方，把请求方法改成该接口声明的方法" + (declared == null ? "" : "（" + declared + "）"),
                location, "请求能正常进入控制器方法，不再返回 405"));
        fixes.add(fix("P2", "如果业务上确实需要用 " + (method == null ? "该方法" : method)
                        + " 访问，在控制器方法上补对应的映射（如 @PostMapping 或 @RequestMapping(method = …)），并同步接口文档",
                location, "接口按新的方法定义对外可用"));
        return new Match("请求方法不支持", conclusion.toString(), List.of(
                "调用方使用的 HTTP 方法与接口定义不一致" + (declared == null ? "" : "（接口只提供 " + declared + "）"),
                "常见诱因：客户端写错了方法、接口调整过映射而调用方没跟上、或把只读的地址当成了提交地址"), fixes);
    }

    private static Match mediaTypeUnsupported(Facts f, String msg) {
        String contentType = firstGroup(msg, "Content-Type '([^']+)' is not supported");
        return new Match("媒体类型不支持",
                "请求的媒体类型不支持：客户端声明的 Content-Type（"
                        + (contentType == null ? "日志里没有给出" : code(contentType))
                        + "）不是这个接口能处理的类型（HTTP 415）。常见于接口要求 application/json，"
                        + "客户端却发了表单、纯文本，或者没有带 Content-Type"
                        + withRequest(f) + "。",
                List.of("请求头 Content-Type 与处理器能接受的类型（@RequestMapping 的 consumes、@RequestBody 的转换器）对不上",
                        "请求体的序列化方式与声明的类型不一致"),
                List.of(
                        fix("P1", "按接口要求设置请求头 Content-Type（JSON 接口通常是 application/json），并确认请求体按该类型序列化",
                                f.controllerRef(), "请求体能被正确读取，不再返回 415"),
                        fix("P2", "如需支持这种类型，在映射的 consumes 里补上，或注册对应的 HttpMessageConverter",
                                f.controllerRef(), "接口按扩展后的类型定义可用")));
    }

    private static Match notAcceptable(Facts f, String msg) {
        return new Match("媒体类型不支持",
                "服务端无法按客户端 Accept 头要求的格式返回响应（HTTP 406）：接口只能产出某些类型（如 application/json），"
                        + "客户端要求的类型不在其中" + withRequest(f) + "。",
                List.of("调用方的 Accept 头与接口能返回的类型（映射的 produces、可用的 HttpMessageConverter）对不上",
                        "常见诱因：浏览器直接打开了 JSON 接口、网关或客户端改写了 Accept"),
                List.of(
                        fix("P1", "核对调用方的 Accept 头，改成接口能返回的类型（JSON 接口通常是 application/json）",
                                f.controllerRef(), "响应能正常写出，不再返回 406"),
                        fix("P2", "如需返回其它类型，在映射的 produces 里补上，并确保有对应的转换器",
                                f.controllerRef(), "接口按扩展后的类型定义可用")));
    }

    private static Match typeMismatch(Facts f, String msg) {
        String name = firstGroup(msg, "Method parameter '([^']+)'");
        String required = firstGroup(msg, "required type '([^']+)'");
        String input = firstGroup(msg, "For input string: \"([^\"]*)\"");
        String conclusion = "参数类型不匹配：接口参数 " + code(name)
                + " 需要 " + code(required == null ? "日志里没有给出的类型" : simpleName(required))
                + "，实际传入的是 " + code(input)
                + "，转换失败（HTTP 400）" + withRequest(f) + "。";
        String location = f.controllerRef();
        return new Match("参数类型不匹配", conclusion, List.of(
                        "调用方传入的参数值不符合接口定义的类型",
                        "常见诱因：把单词或文字写在了数字类型的位置（如路径变量），或者查询参数的值格式不对"),
                List.of(
                        fix("P1", "修正调用方传入的参数值，使其符合接口要求的类型" + (required == null ? "" : "（" + simpleName(required) + "）"),
                                location, "参数能被正确转换，不再返回 400"),
                        fix("P2", "如果这个位置的值本来就该是这种形式，说明调用方理解的接口路径与实际定义不一致，核对接口路径和路径变量的定义",
                                location, "调用方与接口定义对齐")));
    }

    private static Match missingPart(Facts f, String msg, String kind, String regex) {
        String name = firstGroup(msg, regex);
        String location = f.controllerRef();
        return new Match("缺少请求参数",
                "缺少" + kind + "：接口要求必须提供的" + kind + " " + code(name) + " 没有传（HTTP 400）" + withRequest(f) + "。",
                List.of("调用方漏传了 " + kind + " " + code(name),
                        "也可能是参数名改过而调用方没跟上，或者参数放错了位置（查询串 / 请求头 / 路径）"),
                List.of(
                        fix("P1", "调用方补上" + kind + " " + code(name), location, "请求能通过参数解析，进入控制器方法"),
                        fix("P2", "如果该参数应当可选，在控制器参数上标记 required = false 或给出默认值", location, "缺省时接口也能正常处理")));
    }

    private static Match bodyNotReadable(Facts f, String msg) {
        String signature = firstGroup(msg, "Required request body is missing:\\s*(.*)");
        String parseError = firstGroup(msg, "JSON parse error:\\s*(.*?)(?:; nested exception is|$)");
        String location = f.controllerRef();
        String conclusion;
        String fix;
        if (signature != null) {
            String controller = controllerOfSignature(signature);
            if (controller != null) {
                location = controller;
            }
            conclusion = "请求体解析失败：这个接口需要请求体，但请求没有带 body（HTTP 400）"
                    + (controller == null ? "" : "；接口方法 " + code(controller)) + "。";
            fix = "调用方按接口要求带上请求体（通常是 JSON）";
        } else if (parseError != null) {
            conclusion = "请求体解析失败：请求体不是接口能接受的 JSON，解析器报的错是「"
                    + truncate(parseError.strip(), 400) + "」（HTTP 400）" + withRequest(f) + "。";
            fix = "按接口的数据结构修正请求体（字段名、类型、日期与数字的格式要与 DTO 一致）";
        } else {
            conclusion = "请求体解析失败：请求体缺失、不是合法的 JSON，或字段与接口要求的类型和结构对不上（HTTP 400）"
                    + withRequest(f) + "。";
            fix = "核对请求体是否缺失、JSON 是否合法、字段类型是否与接口的 DTO 一致";
        }
        return new Match("请求体解析失败", conclusion,
                List.of("请求体与接口的数据结构（DTO）不匹配，或根本没有请求体"),
                List.of(fix("P1", fix, location, "请求体能被正确反序列化，进入控制器方法")));
    }

    private static Match resourceNotFound(Facts f, String msg) {
        String resource = firstGroup(msg, "No static resource (.+?)\\.?\\s*$");
        String path = resource == null ? f.requestPath() : "/" + resource.strip();
        return new Match("接口不存在",
                "接口不存在：请求的地址 " + code(path)
                        + " 没有任何控制器映射，Spring 转去按静态资源查找也没找到（HTTP 404）。"
                        + "常见于路径写错、接口已改名或被删除、context-path 不对；如果请求的本就是静态资源，说明文件不存在或打包路径变了。",
                List.of("请求的地址与任何映射都对不上",
                        "常见诱因：路径拼写或大小写、接口改名/删除后调用方没跟上、context-path 或网关前缀不一致"),
                List.of(fix("P1", "核对请求地址与接口定义（注意 context-path 和大小写），确认接口是否已被改名或移除",
                        null, "请求落到正确的接口上")));
    }

    private static Match handlerNotFound(Facts f, String msg) {
        Matcher endpoint = Pattern.compile("No endpoint (\\w+) (\\S+?)\\.?\\s*$").matcher(msg);
        boolean found = endpoint.find();
        String method = found ? endpoint.group(1) : f.requestMethod();
        String path = found ? cleanPath(endpoint.group(2)) : f.requestPath();
        // requestText 自带反引号，不能再套一层 code()
        String request = requestText(method, path);
        return new Match("接口不存在",
                "接口不存在：没有能处理 " + (request == null ? "这个请求" : request)
                        + " 的处理器（HTTP 404）。常见于路径写错、接口已改名或被删除，或该路径的映射被条件（params / headers / consumes）排除。",
                List.of("请求的地址（和方法）与任何映射都对不上",
                        "常见诱因：路径拼写、接口改名/删除后调用方没跟上、映射上的条件不满足"),
                List.of(fix("P1", "核对请求地址与接口定义，确认接口是否已被改名、移除，或映射上带了额外的条件",
                        null, "请求落到正确的接口上")));
    }

    /** {@code kind}：0 请求体上的 @Valid 校验，1 查询参数/表单的绑定与校验，2 方法参数或返回值上的约束注解。 */
    private static Match validationFailed(Facts f, String msg, int kind) {
        String location = f.controllerRef();
        String conclusion;
        String fix;
        switch (kind) {
            case 1 -> {
                conclusion = "查询参数或表单绑定失败：参数绑定或 @Valid 校验没有通过（HTTP 400）。"
                        + "具体是哪个字段、违反了哪条约束，记录在异常的 BindingResult 里，堆栈中看不到" + withRequest(f) + "。";
                fix = "按接口文档核对查询参数或表单字段的名称、格式与取值范围；具体错误看接口的返回或全局异常处理器打印的 field error";
            }
            case 2 -> {
                conclusion = "约束校验失败：方法参数或返回值上的约束注解（如 @NotNull、@Size、@Min）没有通过。"
                        + "具体违反了哪些约束，记录在异常的 constraintViolations 里，堆栈中看不到" + withRequest(f) + "。";
                fix = "按约束注解的要求修正入参；具体违反项看异常的 getConstraintViolations()";
            }
            default -> {
                conclusion = "请求体参数校验失败：接口参数上的 @Valid 校验没有通过（HTTP 400）。"
                        + "具体是哪个字段、违反了哪条约束，记录在异常的 BindingResult 里，堆栈中看不到" + withRequest(f) + "。";
                fix = "按接口文档和校验注解修正请求体；要知道具体是哪个字段，看接口的返回或全局异常处理器打印的 field error";
            }
        }
        return new Match("参数校验失败", conclusion,
                List.of("入参不满足接口上的校验规则"),
                List.of(fix("P1", fix, location, "入参通过校验，进入业务逻辑")));
    }

    private static Match nullPointer(String msg) {
        return new Match("空指针",
                msg.isEmpty()
                        ? "空指针：某个对象为 null 时被调用了方法或读取了字段。抛出点就是空值被使用的地方，空值从哪来要看它的上游。"
                        : "空指针：对 null 对象取值或调用方法，异常消息给出了具体位置：" + code(msg),
                List.of("某个对象在使用时是 null", "空值的来源要看抛出点的上游调用链：谁传入的、哪一步没赋值"),
                List.of(fix("P1", "在抛出位置补充空值判断，并沿上游调用链确认该值由谁传入、为何为空",
                        null, "消除触发该异常的空值条件")));
    }

    private static Match classCast(String msg) {
        int detail = msg.indexOf(" (");
        String what = truncate(detail > 0 ? msg.substring(0, detail) : msg, 300);
        return new Match("类型转换",
                "类型转换失败：" + code(what.isEmpty() ? "日志里没有给出细节" : what)
                        + "。常见于集合或泛型的元素类型与强转目标不一致，或缓存、反序列化之后对象的实际类型与预期不同。",
                List.of("对象的实际类型与强转的目标类型不兼容"),
                List.of(fix("P1", "强转前用 instanceof 判断，或修正集合与泛型的声明类型；并确认这个对象的真实类型是怎么产生的",
                        null, "不再抛出类型转换异常")));
    }

    private static Match numberFormat(String msg) {
        String input = firstGroup(msg, "For input string: \"([^\"]*)\"");
        return new Match("类型转换",
                "数字解析失败：" + (input == null
                        ? "字符串不能解析成数字（NumberFormatException 由 Integer、Long、Double 等的解析方法抛出）"
                        : "字符串 " + code(input) + " 不能解析成数字"),
                List.of("交给解析方法的字符串不是合法的数字格式（可能为空、带字母或单位、或超出了数值范围）"),
                List.of(fix("P1", "解析前校验格式，或捕获后给出明确提示；并追查这个字符串的上游来源（用户输入、配置、外部数据）",
                        null, "非法输入得到明确处理，不再中断流程")));
    }

    private static Match indexOutOfBounds(String msg) {
        return new Match("下标越界",
                "下标越界：" + code(msg.isEmpty() ? "日志里没有给出细节" : msg)
                        + "。取值前没有检查数组、字符串或集合的长度。",
                List.of("下标超出了被访问对象的长度范围"),
                List.of(fix("P1", "访问前校验长度或下标；追查下标的来源（循环边界、分页参数、外部输入）",
                        null, "不再发生越界访问")));
    }

    private static Match illegalState(String msg) {
        return new Match("非法状态",
                "非法状态：对象或流程处在不该有的状态时继续执行，业务代码主动抛出了这个异常"
                        + (msg.isEmpty() ? "；异常没有带消息，原因要看抛出点的代码" : "，原因见异常消息：" + code(msg))
                        + "。抛出点就是状态校验的位置。",
                List.of("前置条件没有满足就执行了后续逻辑（漏了初始化、重复调用、并发修改等）"),
                List.of(fix("P1", "按异常消息核对前置条件与调用时序（是否漏了初始化、重复调用或并发修改）",
                        null, "流程在满足前置条件后才继续")));
    }

    private static Match illegalArgument(String msg) {
        return new Match("非法参数",
                "非法参数：业务代码的入参校验没有通过，主动抛出了这个异常"
                        + (msg.isEmpty() ? "；异常没有带消息，原因要看抛出点的代码" : "，原因见异常消息：" + code(msg))
                        + "。抛出点就是校验位置。",
                List.of("传给方法的参数不满足方法内部的校验"),
                List.of(fix("P1", "按异常消息核对入参：调用方传错就修正调用方，防御性校验误伤则放宽条件",
                        null, "入参满足方法要求")));
    }

    private static Match arithmetic(String msg) {
        return new Match("算术异常",
                "算术异常：" + code(msg.isEmpty() ? "整数运算里出现了除数为 0" : msg),
                List.of("整数除法或取模时除数为 0"),
                List.of(fix("P1", "除法或取模前判断除数是否为 0，并追查除数为 0 的来源（配置缺省值、未初始化的计数）",
                        null, "不再因除数为 0 中断")));
    }

    // ─────────────────────────── 小工具 ───────────────────────────

    /** 请求的写法；只知道其中一项时只写那一项，都不知道时为 null。 */
    static String requestText(String method, String path) {
        boolean hasMethod = method != null && !method.isBlank();
        boolean hasPath = path != null && !path.isBlank();
        if (hasMethod && hasPath) {
            return code(method + " " + path);
        }
        return hasMethod ? code(method + " 请求") : hasPath ? code(path) : null;
    }

    /** 「请求是 …」的半句；请求方法与路径都拿不到时返回空串。 */
    private static String withRequest(Facts f) {
        String request = f.requestLabel();
        return request == null ? "" : "；请求是 " + request;
    }

    /** 从 Spring 的「Required request body is missing: public X a.b.C.m(...)」里抠出 a.b.C.m。 */
    static String controllerOfSignature(String signature) {
        Matcher m = Pattern.compile("([\\w.$]+)\\.([\\w$<>]+)\\(").matcher(signature);
        return m.find() ? m.group(1) + "." + m.group(2) : null;
    }

    private static String firstLineGroup(String text, int group) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String firstLine = text.strip().lines().findFirst().orElse("");
        Matcher m = EXCEPTION_LINE.matcher(firstLine);
        if (!m.matches()) {
            return null;
        }
        String value = m.group(group);
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.strip();
    }

    /**
     * 在文本里找第一个匹配并取第 1 组。按「行」匹配：{@code $} 是行尾，{@code .} 不跨行——
     * 事实都在异常消息的那一行里，跨行会把后面的日志原文也吞进结论。
     */
    private static String firstGroup(String text, String regex) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /** 去掉查询串和末尾斜杠。 */
    private static String cleanPath(String path) {
        if (path == null) {
            return null;
        }
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        path = path.strip();
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String simpleName(String type) {
        if (type == null) {
            return null;
        }
        int dot = type.lastIndexOf('.');
        return dot < 0 ? type : type.substring(dot + 1);
    }

    private static String code(String s) {
        return s == null ? "（未知）" : "`" + s.replace("`", "'") + "`";
    }

    private static String truncate(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).strip();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static Map<String, Object> fix(String priority, String suggestion, String affectedCode, String expectedEffect) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("suggestion", suggestion);
        f.put("priority", priority);
        f.put("affectedCode", affectedCode == null ? "" : affectedCode);
        f.put("expectedEffect", expectedEffect);
        return f;
    }
}
