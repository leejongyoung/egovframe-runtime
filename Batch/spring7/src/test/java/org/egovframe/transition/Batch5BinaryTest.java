package org.egovframe.transition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.net.URL;
import java.net.URLClassLoader;

import org.egovframe.rte.bat.item.DefaultItemXmlInitializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ByteArrayResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Batch5BinaryTest {
    private static final Path BASELINE = Path.of("baseline", "target", "test-classes");
    private static final String PROCESSOR = "org/egovframe/customer/LabelProcessor.class";
    private static final String LABEL = """
            <bean id="labels" class="org.egovframe.customer.LabelProcessor">
                <constructor-arg value="org.springframework.batch.item.ItemProcessor"/>
            </bean>
            """;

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
        Path file = Files.writeString(dir.resolve("protected.txt"), "완료된 출력");
        try (var loader = processorLoader(damaged); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            context.getBeanFactory().registerSingleton("target", file.toFile());
            String xml = """
                    <bean id="out" class="java.io.FileOutputStream" destroy-method="close">
                        <constructor-arg ref="target"/>
                    </bean>
                    """ + LABEL;
            assertThatThrownBy(() -> load(context, xml)).isInstanceOf(BeanDefinitionStoreException.class)
                    .hasRootCauseInstanceOf(SecurityException.class);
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

    @Test
    @SuppressWarnings("unchecked")
    void runSealedCustomerPackageWithoutEditingOriginal(@TempDir Path dir) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Sealed", "true");
        Path jar = dir.resolve("sealed.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            output.putNextEntry(new JarEntry(PROCESSOR));
            Files.copy(BASELINE.resolve(PROCESSOR), output);
        }
        byte[] original = Files.readAllBytes(jar);
        try (var loader = processorLoader(jar); var context = new GenericApplicationContext()) {
            context.setClassLoader(loader);
            load(context, LABEL);
            ItemProcessor<String, String> processor = context.getBean("labels", ItemProcessor.class);
            assertThat(processor.process(" 부산 ")).isEqualTo("org.springframework.batch.item.ItemProcessor:부산");
        }
        assertThat(Files.readAllBytes(jar)).isEqualTo(original);
    }
}
