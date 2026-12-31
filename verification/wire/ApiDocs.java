import java.lang.reflect.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.GenericApplicationContext;

/** DB나 메시지 서버 없이 앱의 컨트롤러·라우터·OpenAPI 설정만 등록해 springdoc 문서를 만듭니다. */
public class ApiDocs {
    @org.springframework.boot.SpringBootConfiguration @org.springframework.boot.autoconfigure.EnableAutoConfiguration static class Web { }

    static final sun.misc.Unsafe UNSAFE;
    static { try { var f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); UNSAFE = (sun.misc.Unsafe) f.get(null); } catch (Exception e) { throw new Error(e); } }
    public static void main(String[] a) throws Exception {
        System.setProperty("spring.devtools.restart.enabled", "false");
        Path root = Path.of(a[0]);
        // 웹과 springdoc 외의 자동 설정만 끄고 나머지 조건과 순서는 Boot에 맡깁니다.
        var excluded = new ArrayList<String>();
        for (var urls = ApiDocs.class.getClassLoader().getResources("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"); urls.hasMoreElements(); )
            try (var in = urls.nextElement().openStream()) {
                for (String line : new String(in.readAllBytes()).split("\\R")) {
                    String n = line.replaceFirst("#.*", "").trim(), s = n.substring(n.lastIndexOf('.') + 1);
                    if (!n.isEmpty() && !n.startsWith("org.springdoc") && !(n.startsWith("org.springframework.boot")
                            && s.matches("(WebMvc|DispatcherServlet|HttpEncoding|Multipart|ServletWebServerFactory|TomcatServletWebServer|WebFlux|HttpHandler|ReactiveWebServerFactory|NettyReactiveWebServer|TomcatReactiveWebServer|Jackson|HttpMessageConverters|Codecs|PropertyPlaceholder|ErrorMvc|ErrorWebFlux)AutoConfiguration"))) excluded.add(n);
                }
            }
        var controllers = new ArrayList<Class<?>>(); var routers = new ArrayList<Method>(); var docs = new ArrayList<Method>();
        try (var files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                try {
                    Class<?> c = Class.forName(root.relativize(p).toString().replace('/', '.').replaceAll("\\.class$", ""), false, ApiDocs.class.getClassLoader());
                    if (!c.isAnnotation() && !java.lang.reflect.Modifier.isAbstract(c.getModifiers()) && org.springframework.core.annotation.AnnotatedElementUtils.hasAnnotation(c, org.springframework.stereotype.Controller.class)) controllers.add(c);
                    for (Method m : c.getDeclaredMethods()) if (m.isAnnotationPresent(Bean.class)) {
                        String r = m.getReturnType().getSimpleName();
                        if (r.equals("RouterFunction")) routers.add(m);
                        if (r.matches("OpenAPI|GroupedOpenApi|OpenApiCustomi[sz]er|OperationCustomizer")) docs.add(m);
                    }
                } catch (Throwable ignored) { }
            }
        }
        var app = new SpringApplicationBuilder(Web.class).web(a[1].equals("servlet") ? WebApplicationType.SERVLET : WebApplicationType.REACTIVE)
                .properties("spring.autoconfigure.exclude=" + String.join(",", excluded), "spring.config.location=optional:classpath:/none/", "server.port=0", "server.address=127.0.0.1", "spring.main.banner-mode=off", "logging.level.root=ERROR",
                        "springdoc.api-docs.enabled=true", "spring.cloud.config.enabled=false", "spring.cloud.bootstrap.enabled=false", "spring.main.allow-bean-definition-overriding=true", "spring.mvc.servlet.load-on-startup=1")
                .initializers((ApplicationContextInitializer<GenericApplicationContext>) context -> {
                    for (Class<?> c : controllers) try { context.getBeanFactory().registerSingleton(c.getName(), UNSAFE.allocateInstance(c)); } catch (InstantiationException e) { throw new IllegalStateException(e); }
                    for (Method m : routers) try {
                        for (Class<?> t : m.getParameterTypes()) if (!context.getBeanFactory().containsSingleton(t.getName())) context.getBeanFactory().registerSingleton(t.getName(), UNSAFE.allocateInstance(t));
                        if (!context.containsBeanDefinition(m.getDeclaringClass().getName())) context.registerBeanDefinition(m.getDeclaringClass().getName(), new org.springframework.beans.factory.support.RootBeanDefinition(m.getDeclaringClass()));
                    } catch (InstantiationException e) { throw new IllegalStateException(e); }
                    for (Method m : docs) {
                        m.setAccessible(true);
                        @SuppressWarnings("unchecked") Class<Object> type = (Class<Object>) m.getReturnType();
                        try {
                            Object owner = Modifier.isStatic(m.getModifiers()) ? null : UNSAFE.allocateInstance(m.getDeclaringClass());
                            Object[] args = Arrays.stream(m.getParameterTypes()).map(t -> { try { return t.isInterface() ? Proxy.newProxyInstance(t.getClassLoader(), new Class<?>[]{t}, (x, y, z) -> null) : t == String.class ? "" : UNSAFE.allocateInstance(t); } catch (InstantiationException e) { return null; } }).toArray();
                            Object value = m.invoke(owner, args);
                            var definition = new org.springframework.beans.factory.support.RootBeanDefinition(type, () -> value);
                            definition.setTargetType(org.springframework.core.ResolvableType.forMethodReturnType(m));
                            definition.setResolvedFactoryMethod(m);
                            context.registerBeanDefinition(m.getName(), definition);
                        } catch (Exception e) { System.err.println("SKIP " + m + " " + e + " " + e.getCause()); }
                    }
                });
        try (var context = app.run()) {
            String port = context.getEnvironment().getProperty("local.server.port");
            var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs")).build(), HttpResponse.BodyHandlers.ofString());
            Files.writeString(Path.of(a[2]), response.body());
            System.out.println("status=" + response.statusCode() + " controllers=" + controllers.size() + " routers=" + routers.size() + " docs=" + docs.size() + " bytes=" + response.body().length());
        }
        System.exit(0);
    }
}
