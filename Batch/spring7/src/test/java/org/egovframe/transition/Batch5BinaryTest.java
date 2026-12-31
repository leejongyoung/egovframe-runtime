package org.egovframe.transition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateExpiredException;
import java.util.HexFormat;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.net.URL;
import java.net.URLClassLoader;

import org.egovframe.rte.bat.item.DefaultItemXmlInitializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ByteArrayResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Isolated
class Batch5BinaryTest {
    static final String TRUSTED = "egovframe.batch5.trusted-signers";
    static final String CRL = "egovframe.batch5.crl-source";
    private static final String ISSUER = "egovframe.batch5.crl-issuer";
    static final String HISTORY = "egovframe.batch5.crl-state-dir";
    private static final String WITNESS = "egovframe.batch5.crl-witness";
    private static final String LEDGER = "egovframe.batch5.crl-ledger";
    private static final String RELEASE_ROOT = "egovframe.batch5.crl-release-root";
    static final String PARTNER_CRL = CRL + ".partner";
    private static final String PARTNER_ISSUER = ISSUER + ".partner";
    private static final Path BASELINE = Path.of("baseline", "target", "test-classes");
    private static final String PROCESSOR = "org/egovframe/customer/LabelProcessor.class";
    private static final String LABEL = """
            <bean id="labels" class="org.egovframe.customer.LabelProcessor">
                <constructor-arg value="org.springframework.batch.item.ItemProcessor"/>
            </bean>
            """;

    private String previousHistory;

    private void load(GenericApplicationContext context, String definitions) {
        new DefaultItemXmlInitializer().initialize(context);
        String xml = """
                <beans xmlns="http://www.springframework.org/schema/beans" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                       xsi:schemaLocation="http://www.springframework.org/schema/beans https://www.springframework.org/schema/beans/spring-beans.xsd">
                    %s
                </beans>
                """.formatted(definitions);
        new XmlBeanDefinitionReader(context).loadBeanDefinitions(new ByteArrayResource(xml.getBytes(StandardCharsets.UTF_8)));
        context.refresh();
    }

    @Test
    @SuppressWarnings("unchecked")
    void runOriginalProcessorWithoutChangingApplicationClassPathOrKeys() throws Exception {
        try (var context = new GenericApplicationContext()) {
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            for (String path : new String[] {PROCESSOR, "org/egovframe/customer/CityReader.class",
                    "org/egovframe/transition/ReceiptWriter.class"}) {
                var resource = getClass().getClassLoader().getResource(path);
                assertThat(resource).isNotNull();
                assertThat(resource.toString()).contains("customer.jar!/");
                try (var input = resource.openStream()) {
                    assertThat(input.readAllBytes()).isEqualTo(Files.readAllBytes(BASELINE.resolve(path)));
                }
            }
            assertThat(getClass().getClassLoader().getResource("org/springframework/batch/item/ItemWriter.class")).isNull();
        }
    }

    @Test
    void rejectRemovedConstructorAndChangedReturnTypeBeforeOpeningOutput(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("receipts.txt"), "기존 커밋");
        for (String processor : new String[] {"LegacyProcessor", "LegacyIdProcessor"}) {
            try (var context = new GenericApplicationContext()) {
                context.getBeanFactory().registerSingleton("target", file.toFile());
                String xml = """
                        <bean id="output" class="java.io.FileOutputStream" destroy-method="close">
                            <constructor-arg ref="target"/>
                        </bean>
                        <bean id="processor" class="org.egovframe.customer.%s" lazy-init="true"/>
                        """.formatted(processor);
                assertThatThrownBy(() -> load(context, xml)).isInstanceOf(BeanDefinitionStoreException.class)
                        .hasRootCauseInstanceOf(NoSuchMethodException.class);
                assertThat(Files.readString(file)).isEqualTo("기존 커밋");
            }
        }
    }

    @Test
    void rejectDamagedSignedCopyBeforeOpeningOutput(@TempDir Path dir) throws Exception {
        Path damaged = dir.resolve("damaged.jar");
        try (var source = new JarFile(BASELINE.resolveSibling("customer.jar").toFile(), true);
                var copy = new JarOutputStream(Files.newOutputStream(damaged))) {
            for (var entry : java.util.Collections.list(source.entries())) {
                copy.putNextEntry(new JarEntry(entry.getName()));
                try (var input = source.getInputStream(entry)) {
                    input.transferTo(copy);
                }
                if (PROCESSOR.equals(entry.getName())) {
                    assertThat(entry.getCodeSigners()).isNotEmpty();
                    copy.write(0);
                }
            }
        }
        rejectBeforeOutput(dir, damaged, SecurityException.class, "digest");
    }

    private void rejectBeforeOutput(Path dir, Path source, Class<? extends Throwable> cause, String reason) throws IOException {
        Path file = Files.writeString(dir.resolve("protected.txt"), "완료된 출력");
        try (var loader = processorLoader(source); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            context.getBeanFactory().registerSingleton("target", file.toFile());
            String xml = """
                    <bean id="out" class="java.io.FileOutputStream" destroy-method="close">
                        <constructor-arg ref="target"/>
                    </bean>
                    """ + LABEL;
            assertThatThrownBy(() -> load(context, xml)).isInstanceOf(BeanDefinitionStoreException.class)
                    .hasCauseInstanceOf(SecurityException.class).hasStackTraceContaining(cause.getName())
                    .hasStackTraceContaining(reason);
            assertThat(Files.readString(file)).isEqualTo("완료된 출력");
        }
    }

    private URLClassLoader processorLoader(Path jar) throws IOException {
        return new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader()) {
            @Override public URL getResource(String name) {
                return PROCESSOR.equals(name) ? findResource(name) : super.getResource(name);
            }
        };
    }

    static String fingerprint(String alias) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(BASELINE.resolveSibling(alias + ".cer"))));
    }

    static Path list(String name) {
        return BASELINE.resolveSibling(name + ".crl").toAbsolutePath();
    }

    static Path authority(String name) {
        return BASELINE.resolveSibling("authority").resolve(name + ".crl");
    }

    static void publish(String name, String version) throws IOException {
        Files.copy(list(version), authority(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    static Path witness(String name) {
        return BASELINE.resolveSibling("witness").resolve(name + ".crl");
    }

    static void witness(String name, String version) throws IOException {
        Files.copy(list(version), witness(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static Path ledger(String file) {
        return BASELINE.resolveSibling("ledger").resolve(file);
    }

    private static Path activation(String name) {
        return BASELINE.resolveSibling(name + ".cer.active");
    }

    static void restoreSigningKey(String name, String version) throws IOException {
        Files.writeString(BASELINE.resolveSibling("active").resolve(name), version);
    }

    static void activate(String name, String version) throws IOException {
        Files.copy(BASELINE.resolveSibling("approvals").resolve(name).resolve(version), activation(name),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        restoreSigningKey(name, version);
    }

    static void commitList(String name, String version) throws IOException {
        activate(name, version);
        Files.copy(list(version), ledger(name + ".crl"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    @BeforeEach
    void isolateHistory(@TempDir Path directory) {
        previousHistory = System.setProperty(HISTORY, directory.resolve("history").toString());
    }

    @AfterEach
    void restoreHistory() {
        if (previousHistory == null) {
            System.clearProperty(HISTORY);
        } else {
            System.setProperty(HISTORY, previousHistory);
        }
    }

    // 명시적 로컬 설정은 기존 인수 사례에서만 사용합니다. Boot 재시작은 인증서 주소만 사용합니다.
    @BeforeAll
    static void localLists() {
        System.setProperty(CRL, list("current").toString());
        System.setProperty(PARTNER_CRL, list("foreign").toString());
        System.setProperty(CRL + ".bridge", list("bridge").toString());
        System.setProperty(CRL + ".root", list("root").toString());
    }

    @AfterAll
    static void clearLocalLists() {
        for (String key : new String[] {CRL, PARTNER_CRL, CRL + ".bridge", CRL + ".root"}) {
            System.clearProperty(key);
        }
    }

    @Test
    void rejectAbsentOrUnsafeEmbeddedLocations(@TempDir Path dir) throws Exception {
        String trusted = System.getProperty(TRUSTED);
        String explicit = System.clearProperty(CRL);
        try {
            for (String alias : new String[] {"missing", "unsafe"}) {
                System.setProperty(TRUSTED, fingerprint(alias));
                rejectBeforeOutput(dir, BASELINE.resolveSibling(alias + ".jar"), SecurityException.class, "사용할 수 있는 CRL 배포 지점이 없습니다");
            }
        } finally {
            System.setProperty(CRL, explicit);
            System.setProperty(TRUSTED, trusted);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void requireIncreasingNumbersAndNondecreasingIssueTimes(@TempDir Path dir) throws Exception {
        Path single = BASELINE.resolveSibling("single.jar");
        publish("issuer", "number-10");
        witness("issuer", "number-10");
        commitList("issuer", "number-10");
        String original = System.setProperty(CRL, list("number-10").toString());
        try (var loader = processorLoader(single); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            System.setProperty(CRL, list("number-11").toString());
            witness("issuer", "number-11");
            commitList("issuer", "number-11");
            assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            for (String name : new String[] {"number-10", "number-lower", "number-conflict", "number-older", "issuer-new"}) {
                System.setProperty(CRL, list(name).toString());
                witness("issuer", name);
                commitList("issuer", name);
                rejectBeforeOutput(dir, single, SecurityException.class, "과거 CRL 재전송");
            }
            System.setProperty(CRL, list("number-12").toString());
            witness("issuer", "number-12");
            commitList("issuer", "number-12");
            assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
        } finally {
            System.setProperty(CRL, original);
            publish("issuer", "current");
            witness("issuer", "current");
            commitList("issuer", "current");
        }
    }

    @Test
    void keepRevocationAcrossSourceAndContextChanges(@TempDir Path dir) throws Exception {
        Path single = BASELINE.resolveSibling("single.jar");
        String original = System.setProperty(CRL, list("revoked").toString());
        try {
            publish("issuer", "revoked");
            rejectBeforeOutput(dir, single, SecurityException.class, "폐기된 인증서");
            System.clearProperty(CRL);
            rejectBeforeOutput(dir, single, SecurityException.class, "과거 CRL 재전송");
            System.setProperty(CRL, original);
            rejectBeforeOutput(dir, single, SecurityException.class, "과거 CRL 재전송");
        } finally {
            System.setProperty(CRL, original);
            publish("issuer", "current");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void requireAuthenticatedCurrentListBeforeFirstUse(@TempDir Path dir) throws Exception {
        Path single = BASELINE.resolveSibling("single.jar");
        Path live = BASELINE.resolveSibling("live").resolve("issuer.crl");
        String local = System.getProperty(CRL);
        try {
            publish("issuer", "issuer-new");
            rejectBeforeOutput(dir, single, SecurityException.class, "최신 CRL과 일치하지 않습니다");
            System.clearProperty(CRL);
            rejectBeforeOutput(dir, single, SecurityException.class, "최신 CRL과 일치하지 않습니다");
            Files.delete(authority("issuer"));
            rejectBeforeOutput(dir, single, IOException.class, "HTTP 503");
            publish("issuer", "foreign");
            rejectBeforeOutput(dir, single, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
            publish("issuer", "stale");
            rejectBeforeOutput(dir, single, SecurityException.class, "유효한 CRL이 아닙니다");
            publish("issuer", "issuer-new");
            witness("issuer", "issuer-new");
            commitList("issuer", "issuer-new");
            Files.copy(list("issuer-new"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (var loader = processorLoader(single); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
                ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
                Files.delete(authority("issuer"));
                assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
                Files.copy(list("current"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                witness("issuer", "current");
                commitList("issuer", "current");
                assertThatThrownBy(() -> processor.process(" 부산 ")).isInstanceOf(SecurityException.class)
                        .hasMessageContaining("과거 CRL 재전송");
            }
        } finally {
            System.setProperty(CRL, local);
            publish("issuer", "current");
            witness("issuer", "current");
            commitList("issuer", "current");
            Files.copy(list("current"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectStaleHttpsPublisherAndRememberNewerWitness(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        String local = System.setProperty(CRL, "https://crl.batch.test/issuer.crl");
        try {
            witness("issuer", "revoked");
            rejectBeforeOutput(dir, jar, SecurityException.class, "발급처의 CRL이 대조처보다 오래됐습니다");
            witness("issuer", "current");
            rejectBeforeOutput(dir, jar, SecurityException.class, "과거 CRL 재전송");
            publish("issuer", "issuer-new");
            rejectBeforeOutput(dir, jar, SecurityException.class, "대조처의 CRL이 발급처보다 오래됐습니다");
            witness("issuer", "issuer-new");
            commitList("issuer", "issuer-new");
            try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
                ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
                assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            }
        } finally {
            System.setProperty(CRL, local);
            publish("issuer", "current");
            witness("issuer", "current");
            commitList("issuer", "current");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void requireSeparateWitnessForSingleOrigin(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("solo.jar");
        String trusted = System.setProperty(TRUSTED, fingerprint("solo"));
        try {
            rejectBeforeOutput(dir, jar, SecurityException.class, WITNESS);
            for (String source : new String[] {"http://witness.batch.test/issuer.crl", "https://CRL.batch.test/other.crl", ""}) {
                System.setProperty(WITNESS, source);
                rejectBeforeOutput(dir, jar, SecurityException.class, WITNESS);
            }
            System.setProperty(WITNESS, "https://witness.batch.test/issuer.crl");
            try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
                ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
                assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
            }
        } finally {
            System.clearProperty(WITNESS);
            System.setProperty(TRUSTED, trusted);
        }
    }

    @Test
    void rejectUnverifiableWitnessEvenWithHistory(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        Path aged = witness("issuer").resolveSibling("issuer.aged");
        try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            load(context, LABEL);
            Files.createFile(aged);
            rejectBeforeOutput(dir, jar, IOException.class, "캐시된 CRL");
            Files.delete(aged);
            witness("issuer", "foreign");
            rejectBeforeOutput(dir, jar, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
            witness("issuer", "stale");
            rejectBeforeOutput(dir, jar, SecurityException.class, "유효한 CRL이 아닙니다");
            Files.delete(witness("issuer"));
            rejectBeforeOutput(dir, jar, IOException.class, "HTTP 503");
        } finally {
            Files.deleteIfExists(aged);
            witness("issuer", "current");
        }
    }

    @Test
    void rejectMatchingOldPublicationsOnFirstUseAndKeepCommittedRevision(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        try {
            // 같은 발행 시각이라도 원장에는 더 높은 CRL 번호가 확정됐습니다.
            System.setProperty(CRL, list("number-10").toString());
            publish("issuer", "number-10");
            witness("issuer", "number-10");
            commitList("issuer", "number-11");
            rejectBeforeOutput(dir, jar, SecurityException.class, "두 배포처의 CRL이 발행 원장보다 오래됐습니다");
            commitList("issuer", "number-10");
            rejectBeforeOutput(dir, jar, SecurityException.class, "과거 CRL 재전송");
            System.setProperty(CRL, list("number-11").toString());
            witness("issuer", "number-11");
            rejectBeforeOutput(dir, jar, SecurityException.class, "발행 원장의 CRL이 두 배포처보다 오래됐습니다");
            commitList("issuer", "number-conflict");
            rejectBeforeOutput(dir, jar, SecurityException.class, "발행 정보 충돌");
        } finally {
            System.setProperty(CRL, list("current").toString());
            publish("issuer", "current");
            witness("issuer", "current");
            commitList("issuer", "current");
        }
    }

    @Test
    void rejectReplayedMissingAndSubstitutedLedgerProofs(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            load(context, LABEL);
            for (String mode : new String[] {"replay", "unsigned", "substitute", "aged"}) {
                Path marker = ledger("issuer." + mode);
                try {
                    if ("substitute".equals(mode)) {
                        Files.copy(list("issuer-new"), marker);
                    } else {
                        Files.createFile(marker);
                    }
                    if ("aged".equals(mode)) {
                        rejectBeforeOutput(dir, jar, IOException.class, "캐시된 CRL");
                    } else {
                        rejectBeforeOutput(dir, jar, SecurityException.class, "이번 요청에 대한 발행 원장 증명");
                    }
                } finally {
                    Files.deleteIfExists(marker);
                }
            }
            commitList("issuer", "foreign");
            rejectBeforeOutput(dir, jar, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
            commitList("issuer", "stale");
            rejectBeforeOutput(dir, jar, SecurityException.class, "유효한 CRL이 아닙니다");
            Files.delete(ledger("issuer.crl"));
            rejectBeforeOutput(dir, jar, IOException.class, "HTTP 503");
        } finally {
            commitList("issuer", "current");
        }
    }

    @Test
    void requireIndependentLedgerAndPinnedKey(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        String url = System.clearProperty(LEDGER);
        String key = System.getProperty(LEDGER + "-key");
        try {
            rejectBeforeOutput(dir, jar, SecurityException.class, LEDGER);
            for (String invalid : new String[] {"http://ledger.batch.test/latest/", "https://CRL.batch.test/",
                    "https://witness.batch.test/", "https://ledger.batch.test/latest/?x", "https://localhost/"}) {
                System.setProperty(LEDGER, invalid);
                rejectBeforeOutput(dir, jar, SecurityException.class, LEDGER);
            }
            System.setProperty(LEDGER, url);
            System.clearProperty(LEDGER + "-key");
            rejectBeforeOutput(dir, jar, SecurityException.class, LEDGER + "-key");
            System.setProperty(LEDGER + "-key", java.util.Base64.getEncoder().encodeToString(
                    java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded()));
            rejectBeforeOutput(dir, jar, SecurityException.class, "이번 요청에 대한 발행 원장 증명");
        } finally {
            System.setProperty(LEDGER, url);
            System.setProperty(LEDGER + "-key", key);
        }
    }

    @Test
    void rejectFreshLedgerSignatureOnRetiredReleaseWithoutHistory(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        Path save = Files.createFile(ledger("issuer.save"));
        Path retired = ledger("issuer.retired");
        try {
            try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
            }
            Files.delete(save);
            // 이전 승인서와 활성 증명은 보관하되 원장 서명은 요청마다 새로 받습니다.
            activate("issuer", "revoked");
            System.setProperty(HISTORY, dir.resolve("new-install").toString());
            rejectBeforeOutput(dir, jar, SecurityException.class, "발행 승인 증명이 없거나 원장 CRL과 일치하지 않습니다");
            Files.createFile(retired);
            System.setProperty(HISTORY, dir.resolve("lost-volume").toString());
            rejectBeforeOutput(dir, jar, SecurityException.class, "이번 요청에 대한 활성 발행본 증명");
            Files.delete(retired);
            publish("issuer", "issuer-new");
            witness("issuer", "issuer-new");
            commitList("issuer", "issuer-new");
            System.setProperty(CRL, list("issuer-new").toString());
            try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
                @SuppressWarnings("unchecked")
                ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
                assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            }
        } finally {
            Files.deleteIfExists(save);
            Files.deleteIfExists(retired);
            Files.deleteIfExists(ledger("issuer.ticket"));
            System.setProperty(CRL, list("current").toString());
            publish("issuer", "current");
            witness("issuer", "current");
            commitList("issuer", "current");
        }
    }

    @Test
    void requireSeparateReleaseRootAndLiveProof(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        String root = System.clearProperty(RELEASE_ROOT);
        try {
            rejectBeforeOutput(dir, jar, SecurityException.class, RELEASE_ROOT);
            System.setProperty(RELEASE_ROOT, System.getProperty(LEDGER + "-key"));
            rejectBeforeOutput(dir, jar, SecurityException.class, "원장과 독립된 발행 승인 키");
            System.setProperty(RELEASE_ROOT, java.util.Base64.getEncoder().encodeToString(
                    java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded()));
            rejectBeforeOutput(dir, jar, SecurityException.class, "발행 승인 증명");
        } finally {
            System.setProperty(RELEASE_ROOT, root);
        }
        for (String mode : new String[] {"offline", "no-live"}) {
            Path marker = Files.createFile(ledger("issuer." + mode));
            try {
                rejectBeforeOutput(dir, jar, SecurityException.class,
                        mode.equals("offline") ? "발행본 전용 공개 키가 없습니다" : "활성 발행본 증명");
            } finally {
                Files.deleteIfExists(marker);
            }
        }
    }

    @Test
    void rejectRestoredKeyEvenForIdenticalCrlWithoutHistory(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        String mismatch = "현재 발행 승인서와 다른 CRL 또는 전용 키";
        try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            load(context, LABEL);
            @SuppressWarnings("unchecked")
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            // CRL과 발행 승인 루트를 바꾸지 않고 같은 발행본의 전용 키만 교체합니다.
            activate("issuer", "rotated");
            assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
            restoreSigningKey("issuer", "current");
            assertThatThrownBy(() -> processor.process(" 대구 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining(mismatch);
            System.setProperty(HISTORY, dir.resolve("empty-history").toString());
            rejectBeforeOutput(dir, jar, SecurityException.class, mismatch);
            restoreSigningKey("issuer", "rotated");
            assertThat(processor.process(" 인천 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:인천");
        } finally {
            activate("issuer", "current");
        }
    }

    @Test
    void rejectMissingDamagedOrLinkedActivationBeforeOutput(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("single.jar");
        Path file = activation("issuer");
        byte[] current = Files.readAllBytes(file);
        try {
            Files.delete(file);
            rejectBeforeOutput(dir, jar, SecurityException.class, "현재 발행 승인서(.active)가 필요합니다");
            Files.createSymbolicLink(file, BASELINE.resolveSibling("approvals/issuer/current").toAbsolutePath());
            rejectBeforeOutput(dir, jar, SecurityException.class, "현재 발행 승인서(.active)가 필요합니다");
            Files.delete(file);
            for (byte[] invalid : new byte[][] {java.util.Arrays.copyOf(current, current.length - 1),
                    java.util.Arrays.copyOf(current, current.length + 1), Files.readAllBytes(activation("foreign"))}) {
                Files.write(file, invalid);
                rejectBeforeOutput(dir, jar, SecurityException.class, "현재 발행 승인서와 다른 CRL 또는 전용 키");
            }
        } finally {
            Files.deleteIfExists(file);
            Files.write(file, current);
        }
    }

    @Test
    void rejectCachedHttpsResponseOnFirstUse(@TempDir Path dir) throws Exception {
        Path aged = Files.createFile(authority("issuer").resolveSibling("issuer.aged"));
        try {
            rejectBeforeOutput(dir, BASELINE.resolveSibling("single.jar"), IOException.class, "캐시된 CRL");
        } finally {
            Files.delete(aged);
        }
    }

    @Test
    void rejectDamagedMissingOrUnwritableHistory(@TempDir Path dir) throws Exception {
        Path single = BASELINE.resolveSibling("single.jar");
        try (var loader = processorLoader(single); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            load(context, LABEL);
        }
        Path state = Path.of(System.getProperty(HISTORY));
        Path record;
        try (var paths = Files.walk(state)) {
            record = paths.filter(path -> path.getFileName().toString().equals("latest")).findFirst().orElseThrow();
        }
        Files.writeString(record, "invalid");
        rejectBeforeOutput(dir, single, SecurityException.class, "CRL 이력이 손상");
        Files.delete(record);
        rejectBeforeOutput(dir, single, SecurityException.class, "기존 CRL 이력");
        System.setProperty(HISTORY, Files.createFile(dir.resolve("not-a-directory")).toString());
        rejectBeforeOutput(dir, single, java.nio.file.FileAlreadyExistsException.class, "폐기 여부를 확인할 수 없습니다");
    }

    @Test
    void rejectUnauthenticOrStaleHttpListsBeforeOutput(@TempDir Path dir) throws Exception {
        Path live = BASELINE.resolveSibling("live").resolve("issuer.crl");
        Path jar = BASELINE.resolveSibling("single.jar");
        String explicit = System.clearProperty(CRL);
        try {
            byte[] tampered = Files.readAllBytes(list("current"));
            tampered[tampered.length - 1] ^= 1;
            Files.write(live, tampered);
            rejectBeforeOutput(dir, jar, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
            for (String name : new String[] {"stale", "future"}) {
                Files.copy(list(name), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                rejectBeforeOutput(dir, jar, SecurityException.class, "유효한 CRL이 아닙니다");
            }
            Files.copy(list("foreign"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            rejectBeforeOutput(dir, jar, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
        } finally {
            System.setProperty(CRL, explicit);
            Files.copy(list("current"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void useDistinctDistributionPointsForTheSameIssuer(@TempDir Path dir) throws Exception {
        Path live = BASELINE.resolveSibling("live").resolve("other.crl");
        Path jar = BASELINE.resolveSibling("both.jar");
        String trusted = System.getProperty(TRUSTED);
        String explicit = System.clearProperty(CRL);
        try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
            System.setProperty(TRUSTED, trusted + "," + fingerprint("other"));
            context.setClassLoader(loader);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
            Files.copy(list("other"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertThatThrownBy(() -> processor.process(" 서울 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining("폐기된 인증서");
            rejectBeforeOutput(dir, jar, SecurityException.class, "폐기된 인증서");
        } finally {
            System.setProperty(TRUSTED, trusted);
            System.setProperty(CRL, explicit);
            Files.copy(list("current"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void explicitSourceTakesPrecedenceAndNeverFallsBack(@TempDir Path dir) throws Exception {
        Path live = BASELINE.resolveSibling("live").resolve("issuer.crl");
        String explicit = System.getProperty(CRL);
        try (var context = new GenericApplicationContext()) {
            Files.delete(live);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            Files.copy(list("current"), live);
            System.setProperty(CRL, dir.resolve("missing.crl").toString());
            assertThatThrownBy(() -> processor.process(" 대구 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining(CRL);
        } finally {
            System.setProperty(CRL, explicit);
            Files.copy(list("current"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    void rejectMissingChainOrReissuedIntermediateBeforeOutput(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("customer.jar");
        for (String name : new String[] {"bridge", "root"}) {
            String ca = ISSUER + "." + name;
            String crl = CRL + "." + name;
            String issuer = System.clearProperty(ca);
            String source = System.clearProperty(crl);
            try {
                rejectBeforeOutput(dir, jar, SecurityException.class, "직접 발급기관을 확인할 수 없습니다");
                System.setProperty(ca, issuer);
                System.setProperty(crl, " ");
                rejectBeforeOutput(dir, jar, SecurityException.class, crl);
            } finally {
                System.setProperty(ca, issuer);
                System.setProperty(crl, source);
            }
        }
        String original = System.setProperty(ISSUER + ".bridge",
                BASELINE.resolveSibling("reissued.cer").toAbsolutePath().toString());
        try {
            rejectBeforeOutput(dir, jar, SecurityException.class, "JAR 인증서 체인과 등록한 발급기관이 일치하지 않습니다");
        } finally {
            System.setProperty(ISSUER + ".bridge", original);
        }
    }

    @Test
    void rejectBothRevokedIntermediatesAndUnusableParentLists(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("customer.jar");
        for (String name : new String[] {"bridge", "root"}) {
            String property = CRL + "." + name;
            String original = System.setProperty(property, list(name + "-revoked").toString());
            Path reference = name.equals("bridge") ? authority(name) : BASELINE.resolveSibling("live").resolve("root.crl");
            try {
                Files.copy(list(name + "-revoked"), reference, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                rejectBeforeOutput(dir, jar, SecurityException.class, "폐기된 중간 인증기관");
                System.setProperty(property, list(name + "-stale").toString());
                rejectBeforeOutput(dir, jar, SecurityException.class, "유효한 CRL이 아닙니다");
                System.setProperty(property, list("foreign").toString());
                rejectBeforeOutput(dir, jar, SecurityException.class, "지정한 발급기관의 전체 DER CRL");
            } finally {
                System.setProperty(property, original);
                Files.copy(list(name), reference, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reloadParentListsForExistingProcessor(@TempDir Path dir) throws Exception {
        Path live = Files.copy(list("root"), dir.resolve("root.crl"));
        String original = System.setProperty(CRL + ".root", live.toString());
        try (var context = new GenericApplicationContext()) {
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            Files.copy(list("root-revoked"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertThatThrownBy(() -> processor.process(" 부산 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining("폐기된 중간 인증기관");
        } finally {
            System.setProperty(CRL + ".root", original);
        }
    }

    @Test
    void rejectMissingAmbiguousOrMismatchedCoSignerAuthority(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("customer.jar");
        String partner = System.clearProperty(PARTNER_ISSUER);
        String source = System.getProperty(PARTNER_CRL);
        try {
            rejectBeforeOutput(dir, jar, SecurityException.class, PARTNER_ISSUER);
            System.clearProperty(PARTNER_CRL);
            rejectBeforeOutput(dir, jar, SecurityException.class, "직접 발급기관을 확인할 수 없습니다");
            System.setProperty(PARTNER_ISSUER, partner);
            System.setProperty(PARTNER_CRL, "");
            rejectBeforeOutput(dir, jar, SecurityException.class, PARTNER_CRL);
            System.setProperty(PARTNER_CRL, System.getProperty(CRL));
            rejectBeforeOutput(dir, jar, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
            System.setProperty(PARTNER_CRL, list("partner-stale").toString());
            rejectBeforeOutput(dir, jar, SecurityException.class, "유효한 CRL이 아닙니다");
            System.setProperty(PARTNER_CRL, source);
            System.setProperty(ISSUER + ".duplicate", partner);
            System.setProperty(CRL + ".duplicate", source);
            rejectBeforeOutput(dir, jar, SecurityException.class, "발급기관이 중복");
        } finally {
            System.clearProperty(ISSUER + ".duplicate");
            System.clearProperty(CRL + ".duplicate");
            System.setProperty(PARTNER_ISSUER, partner);
            System.setProperty(PARTNER_CRL, source);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void singleIssuerStillWorksWithoutOtherLists(@TempDir Path dir) throws Exception {
        Path single = BASELINE.resolveSibling("single.jar");
        var extra = new java.util.HashMap<String, String>();
        for (String name : new String[] {"partner", "bridge", "root"}) {
            for (String property : new String[] {ISSUER, CRL}) {
                String key = property + "." + name;
                extra.put(key, System.getProperty(key));
            }
        }
        try {
            System.setProperty(PARTNER_CRL, dir.resolve("unavailable.crl").toString());
            try (var loader = processorLoader(single); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
                ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
                assertThat(processor.process(" 서울 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:서울");
            }
            extra.keySet().forEach(System::clearProperty);
            try (var loader = processorLoader(single); var context = new GenericApplicationContext()) {
                context.setClassLoader(loader);
                load(context, LABEL);
                ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
                assertThat(processor.process(" 인천 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:인천");
            }
        } finally {
            extra.forEach(System::setProperty);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveNamedIssuersBySigningKeyAndRecheckPartner(@TempDir Path dir) throws Exception {
        Path live = Files.copy(list("foreign"), dir.resolve("partner.crl"));
        String issuer = System.clearProperty(ISSUER);
        String source = System.clearProperty(CRL);
        String partnerSource = System.setProperty(PARTNER_CRL, live.toString());
        try (var context = new GenericApplicationContext()) {
            System.setProperty(ISSUER + ".primary", issuer);
            System.setProperty(CRL + ".primary", source);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 대구 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:대구");
            Files.copy(list("partner-revoked"), live, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            assertThatThrownBy(() -> processor.process(" 부산 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining("폐기된 인증서");
        } finally {
            System.clearProperty(ISSUER + ".primary");
            System.clearProperty(CRL + ".primary");
            System.setProperty(PARTNER_CRL, partnerSource);
            System.setProperty(ISSUER, issuer);
            System.setProperty(CRL, source);
        }
    }

    @Test
    void rejectRevokedAndUnverifiableListsBeforeOpeningOutput(@TempDir Path dir) throws Exception {
        Path jar = BASELINE.resolveSibling("customer.jar");
        String current = System.setProperty(CRL, "");
        String issuer = System.getProperty(ISSUER);
        try {
            rejectBeforeOutput(dir, jar, SecurityException.class, CRL);
            System.setProperty(CRL, list("revoked").toString());
            publish("issuer", "revoked");
            rejectBeforeOutput(dir, jar, SecurityException.class, "폐기된 인증서");
            for (String name : new String[] {"stale", "future"}) {
                System.setProperty(CRL, list(name).toString());
                rejectBeforeOutput(dir, jar, SecurityException.class, "유효한 CRL이 아닙니다");
            }
            System.setProperty(CRL, list("foreign").toString());
            rejectBeforeOutput(dir, jar, java.security.SignatureException.class, "폐기 여부를 확인할 수 없습니다");
            System.setProperty(CRL, Files.writeString(dir.resolve("invalid.crl"), "invalid").toString());
            rejectBeforeOutput(dir, jar, java.security.cert.CRLException.class, "폐기 여부를 확인할 수 없습니다");
            System.setProperty(CRL, "http://localhost/issuer.crl");
            rejectBeforeOutput(dir, jar, SecurityException.class, CRL);
            System.setProperty(CRL, current);
            System.clearProperty(ISSUER);
            rejectBeforeOutput(dir, jar, SecurityException.class, ISSUER);
        } finally {
            System.setProperty(CRL, current);
            System.setProperty(ISSUER, issuer);
            publish("issuer", "current");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void recheckEveryCoSignerOnUpdatedList(@TempDir Path dir) throws Exception {
        Path source = Files.copy(list("current"), dir.resolve("issuer.crl"));
        String current = System.setProperty(CRL, source.toString());
        String trusted = System.getProperty(TRUSTED);
        try (var loader = processorLoader(BASELINE.resolveSibling("both.jar"));
                var context = new GenericApplicationContext()) {
            System.setProperty(TRUSTED, trusted + "," + fingerprint("other"));
            context.setClassLoader(loader);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
            Files.copy(list("other"), source, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            witness("issuer", "other");
            witness("other", "other");
            commitList("issuer", "other");
            assertThatThrownBy(() -> processor.process(" 인천 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining("폐기된 인증서");
            Files.delete(source);
            assertThatThrownBy(() -> processor.process(" 서울 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining(CRL);
        } finally {
            System.setProperty(CRL, current);
            System.setProperty(TRUSTED, trusted);
            witness("issuer", "current");
            witness("other", "current");
            commitList("issuer", "current");
        }
    }

    @Test
    void rejectMissingOrMalformedPolicyEvenWithValidSignature(@TempDir Path dir) throws Exception {
        String trusted = System.clearProperty(TRUSTED);
        try {
            Path jar = BASELINE.resolveSibling("customer.jar");
            rejectBeforeOutput(dir, jar, SecurityException.class, TRUSTED);
            for (String bad : new String[] {" ", "*", trusted + ",", trusted + ",not-a-certificate"}) {
                System.setProperty(TRUSTED, bad);
                rejectBeforeOutput(dir, jar, SecurityException.class, TRUSTED);
            }
        } finally {
            System.setProperty(TRUSTED, trusted);
        }
    }

    @Test
    void rejectUnknownSignerAndPartiallySignedArchive(@TempDir Path dir) throws Exception {
        for (String name : new String[] {"other.jar", "both.jar"}) {
            rejectBeforeOutput(dir, BASELINE.resolveSibling(name), SecurityException.class, "허용되지 않은");
        }
        rejectBeforeOutput(dir, BASELINE.resolveSibling("partial.jar"), SecurityException.class, "서명자가 다른 항목");
    }

    @Test
    void rejectExpiredAndWrongPurposeEvenWhenPinned(@TempDir Path dir) throws Exception {
        String trusted = System.setProperty(TRUSTED, fingerprint("expired") + "," + fingerprint("server"));
        try {
            rejectBeforeOutput(dir, BASELINE.resolveSibling("expired.jar"), CertificateExpiredException.class,
                    "서명 인증서 검증 실패");
            rejectBeforeOutput(dir, BASELINE.resolveSibling("server.jar"), SecurityException.class, "코드 서명용");
        } finally {
            System.setProperty(TRUSTED, trusted);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void allowRotationOnlyWhenEverySignerIsApproved() throws Exception {
        String trusted = System.getProperty(TRUSTED);
        try (var loader = processorLoader(BASELINE.resolveSibling("both.jar"));
                var context = new GenericApplicationContext()) {
            System.setProperty(TRUSTED, trusted + ", " + fingerprint("other").toUpperCase(java.util.Locale.ROOT));
            context.setClassLoader(loader);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
            System.setProperty(TRUSTED, trusted);
            assertThatThrownBy(() -> processor.process(" 인천 ")).isInstanceOf(SecurityException.class)
                    .hasMessageContaining("허용되지 않은");
        } finally {
            System.setProperty(TRUSTED, trusted);
        }
    }

    @Test
    void rejectUnsignedEvenWhenSealedAndLooseClasses(@TempDir Path dir) throws Exception {
        rejectBeforeOutput(dir, BASELINE, SecurityException.class, "서명된 Batch 5 사용자 JAR만");
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Sealed", "true");
        Path jar = dir.resolve("sealed.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            output.putNextEntry(new JarEntry(PROCESSOR));
            Files.copy(BASELINE.resolve(PROCESSOR), output);
        }
        byte[] original = Files.readAllBytes(jar);
        rejectBeforeOutput(dir, jar, SecurityException.class, "서명된 Batch 5 사용자 JAR만");
        assertThat(Files.readAllBytes(jar)).isEqualTo(original);
    }
}
