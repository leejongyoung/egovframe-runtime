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
import java.security.InvalidKeyException;
import java.security.SignatureException;
import java.security.cert.CertPathValidator;
import java.security.cert.CertStore;
import java.security.cert.CertificateFactory;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXParameters;
import java.security.cert.PKIXRevocationChecker;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 컨텍스트에 등록한 Batch 5 사용자 JAR을 실행 직전에 현재 발급기관의 전체 CRL로 검증합니다. */
public final class Batch5Revocation {
    private static final String ISSUER = "egovframe.batch5.crl-issuer";
    private static final String SOURCE = "egovframe.batch5.crl-source";
    private static final String WITNESS = "egovframe.batch5.crl-witness";
    private static final Pattern NAMED = Pattern.compile("\\.[A-Za-z0-9_-]+");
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

    private record Authority(X509Certificate issuer, Path activation, String source, URI witness) {
        boolean issued(X509Certificate certificate) throws GeneralSecurityException {
            if (!certificate.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())) {
                return false;
            }
            // 갱신된 CA가 이전 CA와 같은 이름을 사용할 수 있어 실제 서명 키까지 대조합니다.
            try {
                certificate.verify(issuer.getPublicKey());
                return true;
            } catch (SignatureException | InvalidKeyException mismatch) {
                return false;
            }
        }
    }

    private static List<Authority> authorities(CertificateFactory factory) throws IOException, GeneralSecurityException {
        var properties = System.getProperties();
        var suffixes = new HashSet<String>();
        for (String key : properties.stringPropertyNames()) {
            if (key.equals(ISSUER) || key.startsWith(ISSUER + ".")) {
                suffixes.add(key.substring(ISSUER.length()));
            } else if (key.equals(SOURCE) || key.startsWith(SOURCE + ".")) {
                suffixes.add(key.substring(SOURCE.length()));
            } else if (key.equals(WITNESS) || key.startsWith(WITNESS + ".")) {
                suffixes.add(key.substring(WITNESS.length()));
            }
        }
        if (suffixes.isEmpty()) {
            throw new SecurityException(ISSUER + " 설정이 필요합니다.");
        }
        var result = new ArrayList<Authority>(suffixes.size());
        for (String suffix : suffixes) {
            if (!suffix.isEmpty() && !NAMED.matcher(suffix).matches()) {
                throw new SecurityException("발급기관 설정 이름이 올바르지 않습니다.");
            }
            String source = properties.getProperty(SOURCE + suffix);
            if (source != null && source.isBlank()) {
                throw new SecurityException(SOURCE + suffix + " 설정이 필요합니다.");
            }
            String reference = properties.getProperty(WITNESS + suffix);
            URI witness = reference == null ? null : URI.create(reference);
            if (witness != null && (!"https".equalsIgnoreCase(witness.getScheme()) || !Batch5DistributionPoint.eligible(witness))) {
                throw new SecurityException(WITNESS + suffix + "에 유효한 HTTPS 대조처가 필요합니다.");
            }
            Path path = localPath(ISSUER + suffix, properties.getProperty(ISSUER + suffix, ""));
            try (var input = Files.newInputStream(path)) {
                Path activation = path.resolveSibling(path.getFileName() + ".active");
                result.add(new Authority((X509Certificate) factory.generateCertificate(input), activation, source, witness));
            }
        }
        return result;
    }

    private static Authority resolve(X509Certificate certificate, List<Authority> authorities) throws GeneralSecurityException {
        Authority match = null;
        for (var candidate : authorities) {
            if (candidate.issued(certificate)) {
                if (match != null) {
                    throw new SecurityException("같은 서명 인증서에 발급기관이 중복 지정됐습니다.");
                }
                match = candidate;
            }
        }
        if (match == null) {
            throw new SecurityException("인증서의 직접 발급기관을 확인할 수 없습니다.");
        }
        return match;
    }

    // path에는 최종 인증서부터 중간 CA까지, issuers에는 각 인증서의 발급기관부터 루트까지 담습니다.
    private record Chain(List<X509Certificate> path, List<Authority> issuers) { }

    private static Chain chain(CodeSigner signer, List<Authority> authorities) throws GeneralSecurityException {
        var embedded = signer.getSignerCertPath().getCertificates();
        var path = new ArrayList<X509Certificate>();
        var issuers = new ArrayList<Authority>();
        var certificate = (X509Certificate) embedded.get(0);
        int intermediateCount = 0;
        while (true) {
            path.add(certificate);
            Authority authority = resolve(certificate, authorities);
            var issuer = authority.issuer();
            if (path.contains(issuer)) {
                throw new SecurityException("인증서 발급 경로에 순환이 있습니다.");
            }
            // JAR에 빠진 상위 인증서는 운영 설정으로만 보완합니다. 포함된 경로와 다르면 거부합니다.
            if (embedded.size() > path.size() && !issuer.equals(embedded.get(path.size()))) {
                throw new SecurityException("JAR 인증서 체인과 등록한 발급기관이 일치하지 않습니다.");
            }
            issuer.checkValidity();
            boolean[] usage = issuer.getKeyUsage();
            if (issuer.getBasicConstraints() < intermediateCount || issuer.hasUnsupportedCriticalExtension()
                    || (usage != null && (!usage[5] || !usage[6]))) {
                throw new SecurityException("발급기관의 경로 길이 또는 인증서·CRL 서명 권한이 올바르지 않습니다.");
            }
            issuers.add(authority);
            if (authority.issued(issuer)) {
                if (embedded.size() > path.size() + 1) {
                    throw new SecurityException("루트 뒤에 추가 인증서가 있습니다.");
                }
                return new Chain(path, issuers);
            }
            if (!issuer.getSubjectX500Principal().equals(issuer.getIssuerX500Principal())) {
                intermediateCount++;
            }
            certificate = issuer;
        }
    }

    // 같은 CA라도 인증서별로 배포 지점이 다를 수 있어 주소까지 같을 때만 목록을 공유합니다.
    private record ListKey(Authority authority, Batch5DistributionPoint.Sources sources) { }

    static long verify(Set<CodeSigner> signers) {
        try {
            var factory = CertificateFactory.getInstance("X.509");
            var authorities = authorities(factory);
            var chains = new ArrayList<Chain>(signers.size());
            for (var signer : signers) {
                chains.add(chain(signer, authorities));
            }
            var lists = new HashMap<ListKey, X509CRL>();
            var ledger = new Batch5CrlLedger();
            long expiresAt = Long.MAX_VALUE;
            try (var history = new Batch5CrlHistory()) {
                for (var chain : chains) {
                    expiresAt = Math.min(expiresAt, verifyChain(factory, chain, lists, history, ledger));
                }
            }
            if (expiresAt <= System.currentTimeMillis()) {
                throw new SecurityException("검증 중 발급기관 인증서 또는 CRL이 만료됐습니다.");
            }
            return expiresAt;
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            throw new SecurityException("Batch 5 서명 인증서 폐기 여부를 확인할 수 없습니다.", e);
        }
    }

    private static X509CRL loadList(CertificateFactory factory, ListKey key)
            throws IOException, GeneralSecurityException {
        byte[] encoded = key.authority().source() != null ? download(key.authority().source())
                : Batch5DistributionPoint.download(key.sources().primary());
        return validateList(factory, key.authority().issuer(), encoded);
    }

    private static X509CRL currentList(CertificateFactory factory, ListKey key, X509CRL candidate)
            throws IOException, GeneralSecurityException {
        URI point = key.sources().primary();
        String source = key.authority().source();
        if (source != null ? source.startsWith("https://") : "https".equalsIgnoreCase(point.getScheme())) {
            return candidate;
        }
        URI reference = Batch5DistributionPoint.httpsReference(point);
        return validateList(factory, key.authority().issuer(), Batch5DistributionPoint.download(reference));
    }

    private static X509CRL validateList(CertificateFactory factory, X509Certificate issuer, byte[] encoded)
            throws GeneralSecurityException {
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
        return crl;
    }

    private static long verifyChain(CertificateFactory factory, Chain chain, Map<ListKey, X509CRL> lists,
                                    Batch5CrlHistory history, Batch5CrlLedger ledger) throws IOException, GeneralSecurityException {
        var pathLists = new ArrayList<X509CRL>(chain.path().size());
        long expiresAt = Long.MAX_VALUE;
        for (int i = 0; i < chain.path().size(); i++) {
            var authority = chain.issuers().get(i);
            var certificate = chain.path().get(i);
            var sources = Batch5DistributionPoint.sources(certificate, authority.source(), authority.witness());
            var key = new ListKey(authority, sources);
            var crl = lists.get(key);
            boolean first = crl == null;
            if (first) {
                crl = loadList(factory, key);
                history.observe(authority.issuer(), crl, candidate -> currentList(factory, key, candidate));
            }
            if (crl.isRevoked(certificate)) {
                throw new SecurityException(i == 0 ? "폐기된 인증서로 서명된 Batch 5 사용자 JAR입니다."
                        : "폐기된 중간 인증기관이 포함된 Batch 5 사용자 JAR입니다.");
            }
            if (first) {
                var issuer = authority.issuer();
                var witness = validateList(factory, issuer, Batch5DistributionPoint.download(sources.witness()));
                history.corroborate(issuer, witness, "발급처", "대조처");
                // 두 배포처가 같은 과거 목록을 반환할 수 있으므로 발행 원장도 매번 확인합니다.
                var committed = validateList(factory, issuer, ledger.latest(issuer, sources, authority.activation()));
                history.corroborate(issuer, committed, "두 배포처", "발행 원장");
                lists.put(key, crl);
            }
            pathLists.add(crl);
            expiresAt = Math.min(expiresAt, authority.issuer().getNotAfter().getTime());
            expiresAt = Math.min(expiresAt, crl.getNextUpdate().getTime());
        }
        // 중간 CA에서 검증을 끝내지 않고 운영자가 등록한 자체 서명 루트만 신뢰 기준으로 지정합니다.
        var root = chain.issuers().get(chain.issuers().size() - 1).issuer();
        var validator = CertPathValidator.getInstance("PKIX");
        var checker = (PKIXRevocationChecker) validator.getRevocationChecker();
        checker.setOptions(Set.of(PKIXRevocationChecker.Option.PREFER_CRLS, PKIXRevocationChecker.Option.NO_FALLBACK));
        var params = new PKIXParameters(Set.of(new TrustAnchor(root, null)));
        params.addCertPathChecker(checker);
        params.addCertStore(CertStore.getInstance("Collection", new CollectionCertStoreParameters(pathLists)));
        validator.validate(factory.generateCertPath(chain.path()), params);
        return expiresAt;
    }

    private static Path localPath(String property, String value) {
        Path path = Path.of(value);
        if (!path.isAbsolute() || !Files.isRegularFile(path)) {
            throw new SecurityException(property + "에 읽을 수 있는 절대 파일 경로가 필요합니다.");
        }
        return path;
    }

    private static byte[] download(String source) throws IOException {
        if (!source.startsWith("https://")) {
            try (var input = Files.newInputStream(localPath(SOURCE, source))) {
                return read(input);
            }
        }
        // 명시한 주소가 있으면 실패하더라도 인증서의 다른 경로로 전환하지 않습니다.
        var connection = (HttpsURLConnection) URI.create(source).toURL().openConnection();
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Cache-Control", Batch5DistributionPoint.REVALIDATE);
        try {
            if (connection.getResponseCode() != 200) {
                throw new IOException("CRL 조회 실패: HTTP " + connection.getResponseCode());
            }
            Batch5DistributionPoint.checkAge(connection.getHeaderField("Age"));
            try (var input = connection.getInputStream()) {
                return read(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    static byte[] read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new IOException("CRL 크기가 16 MiB를 초과했습니다.");
        }
        return bytes;
    }
}
