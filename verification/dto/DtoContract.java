import java.io.File;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 컨트롤러가 JSON으로 주고받는 애플리케이션 타입을 Spring Boot 3의 Jackson 2 기본값과
 * Spring Boot 4의 Jackson 3 기본값으로 각각 읽고 써서 달라지는 부분만 출력합니다.
 */
class DtoContract {
    static final String[] TOKENS = {"null", "\"\"", "\"5\"", "\"text\"", "1", "1.5", "true", "\"2026-12-31\"",
            "\"2026-12-31T01:02:03\"", "[]", "{}", "[null]"};
    static final com.fasterxml.jackson.databind.ObjectMapper J2 = Jackson2ObjectMapperBuilder.json()
            .featuresToDisable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                    com.fasterxml.jackson.databind.SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS).build();
    static final tools.jackson.databind.json.JsonMapper J3 = jackson3(System.getProperty("jackson3", "default"));

    // Boot 4의 설정 속성이 만드는 매퍼와 같은 구성입니다.
    static tools.jackson.databind.json.JsonMapper jackson3(String variant) {
        var builder = tools.jackson.databind.json.JsonMapper.builder();
        if (variant.contains("jackson2-defaults")) {
            builder.configureForJackson2()
                    .disable(tools.jackson.databind.cfg.DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS,
                            tools.jackson.databind.cfg.DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
                    .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .disable(tools.jackson.databind.MapperFeature.DEFAULT_VIEW_INCLUSION);
        }
        if (variant.contains("null-primitives")) {
            builder.disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
        }
        if (variant.contains("explicit-only")) {
            builder.constructorDetector(tools.jackson.databind.cfg.ConstructorDetector.EXPLICIT_ONLY);
        }
        return builder.findAndAddModules().build();
    }
    static final sun.misc.Unsafe UNSAFE = unsafe();
    static final Set<Path> ROOTS = new LinkedHashSet<>();

    public static void main(String[] args) throws Exception {
        for (String root : args[0].split(File.pathSeparator)) {
            if (Files.isDirectory(Path.of(root))) ROOTS.add(Path.of(root).toRealPath());
        }
        Set<Class<?>> in = new TreeSet<>(Comparator.comparing(Class::getName));
        Set<Class<?>> out = new TreeSet<>(Comparator.comparing(Class::getName));
        int endpoints = 0;
        for (Path root : ROOTS) {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                    String name = root.relativize(file).toString().replace(File.separatorChar, '.');
                    try {
                        Class<?> type = Class.forName(name.substring(0, name.length() - 6), false, DtoContract.class.getClassLoader());
                        for (Method m : type.getDeclaredMethods()) {
                            if (m.isBridge() || !AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class)) continue;
                            boolean body = AnnotatedElementUtils.hasAnnotation(m, ResponseBody.class)
                                    || AnnotatedElementUtils.hasAnnotation(type, ResponseBody.class);
                            if (body) { endpoints++; collect(m.getGenericReturnType(), out); }
                            for (Parameter p : m.getParameters()) {
                                if (p.isAnnotationPresent(RequestBody.class) || p.isAnnotationPresent(RequestPart.class)) {
                                    collect(p.getParameterizedType(), in);
                                }
                            }
                        }
                    } catch (LinkageError | ClassNotFoundException e) {
                        System.out.println("SKIP " + name + " " + e.getClass().getSimpleName());
                    }
                }
            }
        }
        System.out.printf("ENDPOINTS %d REQUEST %d RESPONSE %d%n", endpoints, in.size(), out.size());
        for (Class<?> type : in) read(type);
        for (Class<?> type : out) write(type);
    }

    static boolean app(Class<?> type) {
        try {
            var source = type.getProtectionDomain().getCodeSource();
            return source != null && ROOTS.contains(Path.of(source.getLocation().toURI()).toRealPath());
        } catch (Exception e) {
            return false;
        }
    }

    static void collect(Type type, Set<Class<?>> found) {
        if (type instanceof ParameterizedType p) {
            collect(p.getRawType(), found);
            for (Type arg : p.getActualTypeArguments()) collect(arg, found);
        } else if (type instanceof GenericArrayType a) {
            collect(a.getGenericComponentType(), found);
        } else if (type instanceof WildcardType w) {
            for (Type bound : w.getUpperBounds()) collect(bound, found);
        } else if (type instanceof Class<?> c) {
            if (c.isArray()) collect(c.getComponentType(), found);
            else if (app(c) && !c.isEnum() && !c.isInterface() && found.add(c)) {
                for (Class<?> k = c; k != null && app(k); k = k.getSuperclass()) {
                    for (Field f : k.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers())) collect(f.getGenericType(), found);
                    }
                }
            }
        }
    }

    static void read(Class<?> type) {
        Set<String> known2 = known2(type), known3 = known3(type);
        if (known2 == null || known3 == null || !known2.equals(known3)) {
            System.out.printf("READ-PROPS %s only2=%s only3=%s%n", type.getName(), minus(known2, known3), minus(known3, known2));
        }
        ignored(type);
        String[] empty = {outcome2(type, "{}"), outcome3(type, "{}")};
        if (!empty[0].equals(empty[1])) System.out.printf("READ-EMPTY %s %s -> %s%n", type.getName(), empty[0], empty[1]);
        Set<String> all = new TreeSet<>();
        if (known2 != null) all.addAll(known2);
        if (known3 != null) all.addAll(known3);
        for (String property : all) {
            for (String token : TOKENS) {
                String json = "{\"" + property + "\":" + token + "}";
                String a = outcome2(type, json), b = outcome3(type, json);
                if (!a.equals(b)) System.out.printf("READ %s.%s %s %s -> %s%n", type.getName(), property, token, cut(a), cut(b));
            }
        }
        for (String tail : List.of("{} {}", "{\"unknown\":1}")) {
            String a = outcome2(type, tail), b = outcome3(type, tail);
            if (!a.equals(b)) System.out.printf("READ-DOC %s %s %s -> %s%n", type.getName(), tail, cut(a), cut(b));
        }
    }

    /** 필드와 같은 이름의 속성을 보내도 값이 들어가지 않는 필드입니다. 오류 없이 버려지므로 따로 찾습니다. */
    static void ignored(Class<?> type) {
        for (Class<?> k = type; k != null && app(k); k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                String token = Modifier.isStatic(f.getModifiers()) || f.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonIgnore.class)
                        ? null : token(f.getType());
                if (token == null) continue;
                String json = "{\"" + f.getName() + "\":" + token + "}";
                boolean two = set2(type, f, json), three = set3(type, f, json);
                if (!two || !three) System.out.printf("IGNORED %s %s %s%n", type.getName(), f.getName(), two ? "Jackson 3" : three ? "Jackson 2" : "both");
            }
        }
    }

    static String token(Class<?> type) {
        if (type == String.class) return "\"text\"";
        if (type == boolean.class || type == Boolean.class) return "true";
        if (type.isPrimitive() && type != char.class || Number.class.isAssignableFrom(type)) return "7";
        return Collection.class.isAssignableFrom(type) ? "[]" : null;
    }

    // 읽기에 실패하면 400으로 드러나므로 조용히 버려진 경우로 보지 않습니다.
    static boolean set2(Class<?> type, Field f, String json) {
        try { return assigned(f, J2.readValue(json, type)); } catch (Exception | LinkageError e) { return true; }
    }

    static boolean set3(Class<?> type, Field f, String json) {
        try { return assigned(f, J3.readValue(json, type)); } catch (Exception | LinkageError e) { return true; }
    }

    static boolean assigned(Field f, Object value) throws IllegalAccessException {
        f.setAccessible(true);
        Object v = f.get(value);
        return v != null && !Boolean.FALSE.equals(v) && !"0".equals(v.toString()) && !"0.0".equals(v.toString());
    }

    static void write(Class<?> type) {
        Object value;
        try {
            value = sample(type, 0);
        } catch (Exception | LinkageError e) {
            System.out.println("SKIP-WRITE " + type.getName() + " " + e);
            return;
        }
        String a, b;
        try { a = J2.writeValueAsString(value); } catch (Exception | StackOverflowError e) { a = "FAIL " + root(e); }
        try { b = J3.writeValueAsString(value); } catch (Exception | StackOverflowError e) { b = "FAIL " + root(e); }
        if (a.startsWith("FAIL") || b.startsWith("FAIL")) {
            if (!a.startsWith("FAIL") || !b.startsWith("FAIL")) System.out.printf("WRITE %s %s -> %s%n", type.getName(), cut(a), cut(b));
            else System.out.printf("WRITE-BOTH-FAIL %s %s | %s%n", type.getName(), cut(a), cut(b));
            return;
        }
        try {
            var x = J2.readTree(a);
            var y = J2.readTree(b);
            if (!x.equals(y)) System.out.printf("WRITE %s %s%n", type.getName(), diff("", x, y));
            else if (!a.equals(b)) System.out.println("ORDER " + type.getName());
        } catch (Exception e) {
            System.out.println("COMPARE " + type.getName() + " " + e);
        }
    }

    static String diff(String path, com.fasterxml.jackson.databind.JsonNode a, com.fasterxml.jackson.databind.JsonNode b) {
        if (a == null || b == null || !a.isObject() || !b.isObject()) return path + ": " + a + " => " + b;
        Set<String> names = new TreeSet<>();
        a.fieldNames().forEachRemaining(names::add);
        b.fieldNames().forEachRemaining(names::add);
        return names.stream().filter(n -> !Objects.equals(a.get(n), b.get(n)))
                .map(n -> diff(path + "." + n, a.get(n), b.get(n))).collect(Collectors.joining("; "));
    }

    static Set<String> known2(Class<?> type) {
        try {
            J2.readerFor(type).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue("{\"__probe__\":1}");
            return Set.of();
        } catch (com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException e) {
            return names(e.getKnownPropertyIds());
        } catch (Exception e) {
            return null;
        }
    }

    static Set<String> known3(Class<?> type) {
        try {
            J3.readerFor(type).with(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue("{\"__probe__\":1}");
            return Set.of();
        } catch (tools.jackson.databind.exc.UnrecognizedPropertyException e) {
            return names(e.getKnownPropertyIds());
        } catch (Exception e) {
            return null;
        }
    }

    static Set<String> names(Collection<Object> ids) {
        return ids == null ? Set.of() : ids.stream().map(String::valueOf).collect(Collectors.toCollection(TreeSet::new));
    }

    static Set<String> minus(Set<String> a, Set<String> b) {
        if (a == null) return Set.of("<unreadable>");
        Set<String> result = new TreeSet<>(a);
        if (b != null) result.removeAll(b);
        return result;
    }

    static String outcome2(Class<?> type, String json) {
        try { return dump(J2.readValue(json, type), 0); } catch (Exception | LinkageError e) { return "FAIL " + kind(e); }
    }

    static String outcome3(Class<?> type, String json) {
        try { return dump(J3.readValue(json, type), 0); } catch (Exception | LinkageError e) { return "FAIL " + kind(e); }
    }

    // 두 버전 모두 거절하면 HTTP에서는 같은 400이므로 예외 종류를 구분하지 않습니다.
    static String kind(Throwable e) { return "400"; }

    static String root(Throwable e) {
        while (e.getCause() != null && e.getCause() != e) e = e.getCause();
        return e.getClass().getSimpleName() + " " + e.getMessage();
    }

    static String cut(String s) { return s.replace('\n', ' ').substring(0, Math.min(150, s.length())); }

    static String dump(Object value, int depth) {
        if (value == null || depth > 3) return "null";
        if (value instanceof Collection<?> c) return c.stream().map(v -> dump(v, depth + 1)).toList().toString();
        if (value instanceof Map<?, ?> m) return new TreeMap<>(m).toString();
        if (value.getClass().isArray()) return value.getClass().getSimpleName() + Array.getLength(value);
        if (!app(value.getClass()) || value instanceof Enum<?>) return String.valueOf(value);
        Map<String, String> state = new TreeMap<>();
        for (Class<?> k = value.getClass(); k != null && app(k); k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(value);
                    if (v != null && !"0".equals(v.toString()) && !Boolean.FALSE.equals(v)) state.put(f.getName(), dump(v, depth + 1));
                } catch (Exception e) {
                    state.put(f.getName(), "?");
                }
            }
        }
        return state.toString();
    }

    static Object sample(Type type, int depth) throws Exception {
        if (type instanceof ParameterizedType p) {
            Class<?> raw = (Class<?>) p.getRawType();
            if (Map.class.isAssignableFrom(raw)) return new LinkedHashMap<>(Map.of("키", "값"));
            if (Collection.class.isAssignableFrom(raw) || raw == Iterable.class) {
                Object item = depth > 2 ? null : sample(p.getActualTypeArguments()[0], depth + 1);
                Collection<Object> items = Set.class.isAssignableFrom(raw) ? new LinkedHashSet<>() : new ArrayList<>();
                if (item != null) items.add(item);
                return items;
            }
            return raw == Optional.class ? Optional.empty() : sample(raw, depth);
        }
        if (!(type instanceof Class<?> c)) return type instanceof TypeVariable<?> ? "값" : null;
        if (c == String.class || c == Object.class || c == CharSequence.class) return "가<나>\"1";
        if (c == int.class || c == Integer.class) return 7;
        if (c == long.class || c == Long.class) return 8L;
        if (c == short.class || c == Short.class) return (short) 6;
        if (c == double.class || c == Double.class) return 1.5;
        if (c == float.class || c == Float.class) return 2.5f;
        if (c == boolean.class || c == Boolean.class) return true;
        if (c == char.class || c == Character.class) return 'A';
        if (c == byte.class || c == Byte.class) return (byte) 1;
        if (c == java.math.BigDecimal.class) return new java.math.BigDecimal("10.50");
        if (c == java.math.BigInteger.class) return java.math.BigInteger.TEN;
        if (c == java.time.LocalDate.class) return java.time.LocalDate.of(2026, 12, 31);
        if (c == java.time.LocalDateTime.class) return java.time.LocalDateTime.of(2026, 12, 31, 1, 2, 3);
        if (c == java.time.LocalTime.class) return java.time.LocalTime.of(1, 2, 3);
        if (c == java.util.Date.class) return new java.util.Date(1798678923000L);
        if (c == java.sql.Timestamp.class) return new java.sql.Timestamp(1798678923000L);
        if (c == java.sql.Date.class) return new java.sql.Date(1798678923000L);
        if (c.isEnum()) return c.getEnumConstants()[0];
        if (c.isArray()) {
            Object array = Array.newInstance(c.getComponentType(), 1);
            Array.set(array, 0, sample(c.getComponentType(), depth + 1));
            return array;
        }
        if (Collection.class.isAssignableFrom(c) && c.isInterface()) return new ArrayList<>();
        if (Map.class.isAssignableFrom(c)) return new LinkedHashMap<>(Map.of("키", "값"));
        if (!app(c) || c.isInterface() || Modifier.isAbstract(c.getModifiers()) || depth > 3) return null;
        if (c.isRecord()) {
            var components = c.getRecordComponents();
            Object[] arguments = new Object[components.length];
            for (int i = 0; i < components.length; i++) arguments[i] = sample(components[i].getGenericType(), depth + 1);
            var constructor = c.getDeclaredConstructor(Arrays.stream(components).map(RecordComponent::getType).toArray(Class[]::new));
            constructor.setAccessible(true);
            return constructor.newInstance(arguments);
        }
        Object value = UNSAFE.allocateInstance(c);
        for (Class<?> k = c; k != null && app(k); k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object v = sample(f.getGenericType(), depth + 1);
                if (v != null) f.set(value, v);
            }
        }
        return value;
    }

    static sun.misc.Unsafe unsafe() {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (sun.misc.Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
