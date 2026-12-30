/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.springframework.beans.factory.config.ConfigurableBeanFactory;

import javax.net.ssl.HttpsURLConnection;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.GeneralSecurityException;
import java.security.cert.CertPathValidator;
import java.security.cert.CertStore;
import java.security.cert.CertificateFactory;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXParameters;
import java.security.cert.PKIXRevocationChecker;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 컨텍스트에 등록한 Batch 5 사용자 JAR을 실행 직전에 현재 발급기관의 전체 CRL로 검증합니다. */
public final class Batch5Revocation {
    private static final String ISSUER = "egovframe.batch5.crl-issuer";
    private static final String SOURCE = "egovframe.batch5.crl-source";
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private final Set<CodeSigner> registered = new HashSet<>();

    private Batch5Revocation() {
    }

    static void register(ConfigurableBeanFactory factory, Set<CodeSigner> signers) {
        String name = Batch5Revocation.class.getName();
        var policy = (Batch5Revocation) factory.getSingleton(name);
        if (policy == null) {
            policy = new Batch5Revocation();
            factory.registerSingleton(name, policy);
        }
        if (!policy.registered.containsAll(signers)) {
            verify(signers);
            policy.registered.addAll(signers);
        }
    }

    /** 장시간 실행 중인 실행기도 새 JobExecution을 만들기 전에 최신 목록을 다시 읽습니다. */
    public void verifyBeforeLaunch() {
        Batch5SignerPolicy.requireAllowed(registered.toArray(CodeSigner[]::new));
        verify(registered);
    }

    static long verify(Set<CodeSigner> signers) {
        try {
            var factory = CertificateFactory.getInstance("X.509");
            X509Certificate issuer;
            try (var input = Files.newInputStream(localPath(ISSUER))) {
                issuer = (X509Certificate) factory.generateCertificate(input);
            }
            issuer.checkValidity();
            boolean[] usage = issuer.getKeyUsage();
            if (issuer.getBasicConstraints() < 0 || issuer.hasUnsupportedCriticalExtension()
                    || (usage != null && (!usage[5] || !usage[6]))) {
                throw new SecurityException("인증서와 CRL 서명 권한이 있는 발급기관이 필요합니다.");
            }
            byte[] encoded = download();
            var crl = (X509CRL) factory.generateCRL(new ByteArrayInputStream(encoded));
            // 델타·분할·간접 CRL은 단독으로 '미폐기'를 입증할 수 없습니다.
            if (!Arrays.equals(encoded, crl.getEncoded()) || !issuer.getSubjectX500Principal().equals(crl.getIssuerX500Principal())
                    || crl.hasUnsupportedCriticalExtension() || crl.getExtensionValue("2.5.29.27") != null
                    || crl.getExtensionValue("2.5.29.28") != null) {
                throw new SecurityException("지정한 발급기관의 전체 DER CRL이 필요합니다.");
            }
            crl.verify(issuer.getPublicKey());
            Date now = new Date();
            if (crl.getThisUpdate().after(now) || crl.getNextUpdate() == null || !crl.getNextUpdate().after(now)) {
                throw new SecurityException("현재 시점에 유효한 CRL이 아닙니다.");
            }
            var validator = CertPathValidator.getInstance("PKIX");
            var checker = (PKIXRevocationChecker) validator.getRevocationChecker();
            checker.setOptions(Set.of(PKIXRevocationChecker.Option.PREFER_CRLS, PKIXRevocationChecker.Option.NO_FALLBACK));
            var params = new PKIXParameters(Set.of(new TrustAnchor(issuer, null)));
            params.addCertPathChecker(checker);
            params.addCertStore(CertStore.getInstance("Collection", new CollectionCertStoreParameters(List.of(crl))));
            for (var signer : signers) {
                var leaf = (X509Certificate) signer.getSignerCertPath().getCertificates().get(0);
                if (crl.isRevoked(leaf)) {
                    throw new SecurityException("폐기된 인증서로 서명된 Batch 5 사용자 JAR입니다.");
                }
                validator.validate(factory.generateCertPath(List.of(leaf)), params);
            }
            return Math.min(issuer.getNotAfter().getTime(), crl.getNextUpdate().getTime());
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            throw new SecurityException("Batch 5 서명 인증서 폐기 여부를 확인할 수 없습니다.", e);
        }
    }

    private static Path localPath(String property) {
        Path path = Path.of(System.getProperty(property, ""));
        if (!path.isAbsolute() || !Files.isRegularFile(path)) {
            throw new SecurityException(property + "에 읽을 수 있는 절대 파일 경로가 필요합니다.");
        }
        return path;
    }

    private static byte[] download() throws IOException {
        String source = System.getProperty(SOURCE, "");
        if (!source.startsWith("https://")) {
            try (var input = Files.newInputStream(localPath(SOURCE))) {
                return read(input);
            }
        }
        // 인증서 안의 URL이나 리디렉션을 따르지 않고 운영자가 지정한 주소만 사용합니다.
        var connection = (HttpsURLConnection) URI.create(source).toURL().openConnection();
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        try {
            if (connection.getResponseCode() != 200) {
                throw new IOException("CRL 조회 실패: HTTP " + connection.getResponseCode());
            }
            try (var input = connection.getInputStream()) {
                return read(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new IOException("CRL 크기가 16 MiB를 초과했습니다.");
        }
        return bytes;
    }
}
