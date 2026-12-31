import java.lang.reflect.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.*;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.HandlerMethod;

/** DB 없이 앱의 컨트롤러와 예외 처리기만 띄워, 컨트롤러에 도달하기 전에 거절되는 요청의 오류 응답을 기록합니다. */
public class ErrorDocs {
    @org.springframework.boot.SpringBootConfiguration @org.springframework.boot.autoconfigure.EnableAutoConfiguration static class Web { }

    static final sun.misc.Unsafe UNSAFE;
    static { try { var f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); UNSAFE = (sun.misc.Unsafe) f.get(null); } catch (Exception e) { throw new Error(e); } }

    record Endpoint(String method, String path, Method handler) { }

    public static void main(String[] a) throws Exception {
        System.setProperty("spring.devtools.restart.enabled", "false");
        Locale.setDefault(Locale.KOREAN);
        Path root = Path.of(a[0]);
        var excluded = new ArrayList<String>();
        for (var urls = ErrorDocs.class.getClassLoader().getResources("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"); urls.hasMoreElements(); )
            try (var in = urls.nextElement().openStream()) {
                for (String line : new String(in.readAllBytes()).split("\\R")) {
                    String n = line.replaceFirst("#.*", "").trim(), s = n.substring(n.lastIndexOf('.') + 1);
                    if (!n.isEmpty() && !(n.startsWith("org.springframework.boot")
                            && s.matches("(WebMvc|DispatcherServlet|HttpEncoding|Multipart|ServletWebServerFactory|TomcatServletWebServer|WebFlux|HttpHandler|ReactiveWebServerFactory|NettyReactiveWebServer|TomcatReactiveWebServer|Jackson|HttpMessageConverters|Codecs|PropertyPlaceholder|ErrorMvc|ErrorWebFlux|Validation)AutoConfiguration"))) excluded.add(n);
                }
            }
        var controllers = new ArrayList<Class<?>>(); var advices = new ArrayList<Class<?>>();
        try (var files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                try {
                    Class<?> c = Class.forName(root.relativize(p).toString().replace('/', '.').replaceAll("\\.class$", ""), false, ErrorDocs.class.getClassLoader());
                    if (c.isAnnotation() || Modifier.isAbstract(c.getModifiers())) continue;
                    if (AnnotatedElementUtils.hasAnnotation(c, ControllerAdvice.class)) advices.add(c);
                    else if (AnnotatedElementUtils.hasAnnotation(c, Controller.class)) controllers.add(c);
                } catch (Throwable ignored) { }
            }
        }
        var app = new SpringApplicationBuilder(Web.class).web(a[1].equals("servlet") ? WebApplicationType.SERVLET : WebApplicationType.REACTIVE)
                .properties("spring.autoconfigure.exclude=" + String.join(",", excluded), "spring.config.location=optional:classpath:/none/", "server.port=0", "server.address=127.0.0.1",
                        "spring.main.banner-mode=off", "logging.level.root=OFF", "spring.cloud.config.enabled=false", "spring.cloud.bootstrap.enabled=false")
                .initializers((ApplicationContextInitializer<GenericApplicationContext>) context -> {
                    // 요청이 컨트롤러 본문까지 가지 않으므로 의존성은 채우지 않습니다. 예외 처리기는 MessageSource만 필요합니다.
                    for (Class<?> c : controllers) try { context.getBeanFactory().registerSingleton(c.getName(), UNSAFE.allocateInstance(c)); } catch (InstantiationException e) { throw new IllegalStateException(e); }
                    for (Class<?> c : advices) {
                        var definition = new org.springframework.beans.factory.support.RootBeanDefinition(c);
                        definition.setAutowireMode(org.springframework.beans.factory.support.AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
                        context.registerBeanDefinition(c.getName(), definition);
                    }
                });
        var out = new TreeMap<String, String>();
        try (var context = app.run()) {
            String base = "http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port");
            var client = HttpClient.newHttpClient();
            for (Endpoint e : endpoints(context.getBean("requestMappingHandlerMapping"))) {
                String url = base + e.path.replaceAll("\\{\\*?[^}]+}", "1");
                boolean body = false, form = false, parameter = false, number = false;
                for (Parameter p : e.handler.getParameters()) {
                    if (p.isAnnotationPresent(RequestBody.class)) body = true;
                    if (p.isAnnotationPresent(RequestPart.class)) form = true;
                    var rp = p.getAnnotation(RequestParam.class);
                    if (rp != null && rp.required() && rp.defaultValue().equals(ValueConstants.DEFAULT_NONE)) parameter = true;
                    if (p.isAnnotationPresent(PathVariable.class) && (Number.class.isAssignableFrom(p.getType()) || p.getType() == int.class || p.getType() == long.class)) number = true;
                }
                String key = e.method + " " + e.path + " ";
                if (number) send(client, out, key + "path-type", e.method, base + e.path.replaceAll("\\{\\*?[^}]+}", "x"), body ? "{}" : null, "application/json", "application/json");
                if (body) {
                    send(client, out, key + "malformed-json", e.method, url, "{\"a\":", "application/json", "application/json");
                    send(client, out, key + "wrong-structure", e.method, url, "\"text\"", "application/json", "application/json");
                    send(client, out, key + "empty-body", e.method, url, null, "application/json", "application/json");
                    send(client, out, key + "content-type", e.method, url, "text", "text/plain", "application/json");
                }
                if (parameter && !body && !form) send(client, out, key + "missing-parameter", e.method, url, null, null, "application/json");
                if (form) send(client, out, key + "not-multipart", e.method, url, "{}", "application/json", "application/json");
            }
            send(client, out, "* unknown-path", "GET", base + "/no/such/path", null, null, "application/json");
            var first = endpoints(context.getBean("requestMappingHandlerMapping"));
            if (!first.isEmpty()) send(client, out, "* wrong-method", "TRACEX", base + first.get(0).path.replaceAll("\\{\\*?[^}]+}", "1"), null, null, "application/json");
        }
        var text = new StringBuilder();
        out.forEach((k, v) -> text.append(k).append('\t').append(v).append('\n'));
        Files.writeString(Path.of(a[2]), text);
        System.out.println("controllers=" + controllers.size() + " advices=" + advices.size() + " cases=" + out.size());
        System.exit(0);
    }

    static void send(HttpClient client, Map<String, String> out, String key, String method, String url, String body, String type, String accept) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Accept", accept).header("Accept-Language", "ko").timeout(java.time.Duration.ofSeconds(20));
        if (type != null) request.header("Content-Type", type);
        var r = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        out.put(key, r.statusCode() + "\t" + r.headers().firstValue("Content-Type").orElse("-") + "\t" + r.body().replaceAll("[\\r\\n\\t]+", " "));
    }

    /** 서블릿과 리액티브 매핑은 타입이 다르지만 필요한 접근자의 이름은 같습니다. */
    static List<Endpoint> endpoints(Object mapping) throws Exception {
        var all = new ArrayList<Endpoint>();
        var methods = (Map<?, ?>) mapping.getClass().getMethod("getHandlerMethods").invoke(mapping);
        for (var entry : methods.entrySet()) {
            var handler = (HandlerMethod) entry.getValue();
            if (handler.getBeanType().getName().startsWith("org.springframework.") || !json(handler)) continue;
            Object info = entry.getKey();
            Collection<?> patterns;
            try { patterns = (Collection<?>) info.getClass().getMethod("getPatternValues").invoke(info); }
            catch (NoSuchMethodException e) { Object c = info.getClass().getMethod("getPatternsCondition").invoke(info); patterns = (Collection<?>) c.getClass().getMethod("getPatterns").invoke(c); }
            Object condition = info.getClass().getMethod("getMethodsCondition").invoke(info);
            var verbs = (Collection<?>) condition.getClass().getMethod("getMethods").invoke(condition);
            for (Object p : patterns) for (Object v : verbs.isEmpty() ? List.of("POST") : verbs) all.add(new Endpoint(v.toString(), p.toString(), handler.getMethod()));
        }
        all.sort(Comparator.comparing(Endpoint::path).thenComparing(Endpoint::method));
        return all;
    }

    static boolean json(HandlerMethod h) {
        return AnnotatedElementUtils.hasAnnotation(h.getBeanType(), ResponseBody.class) || h.hasMethodAnnotation(ResponseBody.class)
                || org.springframework.http.HttpEntity.class.isAssignableFrom(h.getMethod().getReturnType());
    }
}
