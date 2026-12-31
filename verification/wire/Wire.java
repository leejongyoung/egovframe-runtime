import java.lang.reflect.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cloud.function.json.JsonMapper;

/** 앱의 실제 클래스 경로에서 Spring Cloud Function이 고른 변환기로 메시지를 쓰거나 읽습니다. */
public class Wire {
    static final Instant TIME = Instant.parse("2026-12-31T01:20:30.123456789Z");

    static Class<?> find(String... names) throws Exception {
        for (String n : names) try { return Class.forName(n); } catch (ClassNotFoundException ignored) { }
        throw new ClassNotFoundException(names[0]);
    }

    public static void main(String[] a) throws Exception {
        System.setProperty("spring.devtools.restart.enabled", "false"); TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        Class<?> jackson = find("org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration",
                "org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration");
        Class<?> functions = find("org.springframework.cloud.function.context.config.ContextFunctionCatalogAutoConfiguration");
        try (var context = new SpringApplicationBuilder(jackson, functions).web(WebApplicationType.NONE)
                .properties("spring.config.location=optional:classpath:/none/", "spring.main.banner-mode=off", "logging.level.root=ERROR",
                        "spring.devtools.restart.enabled=false", "spring.cloud.config.enabled=false", "spring.cloud.bootstrap.enabled=false").run()) {
            JsonMapper mapper = context.getBean(JsonMapper.class);
            for (int i = 1; i < a.length; i += 2) {
                Class<?> type = Class.forName(a[i]);
                Path file = Path.of(a[i + 1]);
                if (a[0].equals("write")) {
                    Files.write(file, mapper.toJson(sample(type, 0)));
                } else {
                    String result;
                    try { result = dump(mapper.fromJson(Files.readAllBytes(file), type), 0); }
                    catch (Throwable e) { Throwable c = e; while (c.getCause() != null && c.getCause() != c) c = c.getCause();
                        result = "FAIL " + c.getClass().getSimpleName() + ": " + String.valueOf(c.getMessage()).split("\n")[0]; }
                    System.out.println(">>> " + result);
                }
            }
        }
    }

    static List<Field> fields(Class<?> c) {
        var all = new ArrayList<Field>();
        for (; c != null && c != Object.class; c = c.getSuperclass())
            for (Field f : c.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) { f.setAccessible(true); all.add(f); }
        return all;
    }

    static Object sample(Type t, int depth) throws Exception {
        if (t instanceof ParameterizedType p) {
            Class<?> raw = (Class<?>) p.getRawType();
            if (List.class.isAssignableFrom(raw) || raw == Collection.class) return new ArrayList<>(List.of(sample(p.getActualTypeArguments()[0], depth + 1)));
            t = raw;
        }
        Class<?> c = (Class<?>) t;
        if (c == String.class) return "한글 \"값\" <b>&</b> / 1";
        if (c == int.class || c == Integer.class) return 7;
        if (c == long.class || c == Long.class) return 9007199254740993L;
        if (c == boolean.class || c == Boolean.class) return true;
        if (c == float.class || c == Float.class) return 36.6f;
        if (c == double.class || c == Double.class) return 0.1d;
        if (c == LocalDateTime.class) return LocalDateTime.ofInstant(TIME, ZoneId.of("Asia/Seoul"));
        if (c == LocalDate.class) return LocalDate.of(2026, 12, 31);
        if (c == Date.class) return Date.from(TIME);
        if (c.isEnum()) return c.getEnumConstants()[0];
        if (c.getName().equals("org.springframework.data.domain.Sort"))
            return c.getMethod("by", String[].class).invoke(null, (Object) new String[]{"name", "id"});
        var constructor = c.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object value = constructor.newInstance();
        if (depth < 4) for (Field f : fields(c)) f.set(value, sample(f.getGenericType(), depth + 1));
        return value;
    }

    static String dump(Object v, int depth) throws Exception {
        if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean || v instanceof Enum || v instanceof java.time.temporal.Temporal) return String.valueOf(v);
        if (v instanceof Date d) return "Date(" + d.toInstant() + ")";
        if (v instanceof Collection<?> c) { var out = new ArrayList<String>(); for (Object o : c) out.add(dump(o, depth + 1)); return out.toString(); }
        var out = new ArrayList<String>();
        for (Field f : fields(v.getClass())) out.add(f.getName() + "=" + dump(f.get(v), depth + 1));
        return out.toString();
    }
}
