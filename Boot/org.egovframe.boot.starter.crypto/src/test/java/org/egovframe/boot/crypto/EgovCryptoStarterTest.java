/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.egovframe.boot.crypto;

import org.egovframe.boot.crypto.service.EgovEnvCryptoService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class EgovCryptoStarterTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
    }

    private ApplicationContextRunner application(boolean crypto) {
        String key = UUID.randomUUID().toString();
        EgovPasswordEncoder encoder = new EgovPasswordEncoder();
        encoder.setAlgorithm("SHA-256");
        return new ApplicationContextRunner().withUserConfiguration(Application.class)
                .withPropertyValues(
                        "org.egovframe.crypto.crypto=" + crypto,
                        "org.egovframe.crypto.algorithm=SHA-256",
                        "org.egovframe.crypto.algorithm-key=" + key,
                        "org.egovframe.crypto.algorithm-key-hash=" + encoder.encryptPassword(key),
                        "org.egovframe.crypto.crypto-block-size=2048");
    }

    @Test
    void roundTripsUtf8AndDecryptsDatabaseFields() {
        application(true).run(context -> {
            assertThat(context).hasNotFailed();
            EgovEnvCryptoService service = context.getBean(EgovEnvCryptoService.class);
            assertThat(service.getCryptoBlockSize()).isEqualTo(2048);

            String text = "서울 + 부산 / 27%";
            String encrypted = service.encrypt(text);
            assertThat(encrypted).isNotBlank().isNotEqualTo(text);
            assertThat(service.decrypt(encrypted)).isEqualTo(text);
            service.setUsername(encrypted);
            assertThat(service.getUsername()).isEqualTo(text);
        });
    }

    @Test
    void disablingDatabaseDecryptionKeepsConfiguredValuesAndExplicitEncryption() {
        application(false).withPropertyValues("Globals.DbType=Sample", "Globals.Sample.UserName=사용자")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    EgovEnvCryptoService service = context.getBean(EgovEnvCryptoService.class);
                    assertThat(service.getUsername()).isEqualTo("사용자");

                    String encrypted = service.encrypt("사용자");
                    assertThat(encrypted).isNotBlank().isNotEqualTo("사용자");
                    service.setUsername(encrypted);
                    assertThat(service.getUsername()).isEqualTo(encrypted);
                });
    }
}
