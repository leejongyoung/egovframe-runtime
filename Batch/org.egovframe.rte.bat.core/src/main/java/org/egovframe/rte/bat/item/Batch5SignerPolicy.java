/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.springframework.batch.core.scope.context.StepSynchronizationManager;

import java.io.IOException;
import java.io.OutputStream;
import java.security.CodeSigner;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/** 운영자가 별도 경로로 확인한 서명 인증서만 허용합니다. JAR 자체에서 신뢰 기준을 가져오지 않습니다. */
final class Batch5SignerPolicy {
    private static final String PROPERTY = "egovframe.batch5.trusted-signers";
    private static final String CODE_SIGNING = "1.3.6.1.5.5.7.3.3";
    private static final Pattern SIGNATURE = Pattern.compile(
            "META-INF/(?:MANIFEST\\.MF|[^/]+\\.(?:SF|RSA|DSA|EC))", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    private final CodeSigner[] signers;
    private final long validFrom;
    private final long validUntil;
    private final String configured;
    private final Set<CodeSigner> approved;
    private volatile StepCheck checked;

    private record StepCheck(long id, long expiresAt) { }

    Batch5SignerPolicy(Class<?> original) {
        signers = original.getProtectionDomain().getCodeSource().getCodeSigners();
        configured = System.getProperty(PROPERTY, "");
        approved = requireAllowed(signers, configured);
        long start = Long.MIN_VALUE;
        long end = Long.MAX_VALUE;
        for (var signer : signers) {
            var leaf = (X509Certificate) signer.getSignerCertPath().getCertificates().get(0);
            start = Math.max(start, leaf.getNotBefore().getTime());
            end = Math.min(end, leaf.getNotAfter().getTime());
        }
        validFrom = start;
        validUntil = end;
    }

    // 스트림이 없는 프로세서도 재사용됩니다. 항목마다 인증서 다이제스트를 다시 계산하지 않습니다.
    void check(String callback) {
        long now = System.currentTimeMillis();
        String current = System.getProperty(PROPERTY, "");
        if (now < validFrom || now > validUntil || !configured.equals(current)) {
            requireAllowed(signers, current);
        }
        var context = StepSynchronizationManager.getContext();
        var previous = checked;
        // 새 스텝·스트림에는 이전 실행의 결과를 재사용하지 않습니다. 실행 중에도 nextUpdate를 넘기지 않습니다.
        if (context == null || previous == null || previous.id() != context.getStepExecution().getId()
                || now >= previous.expiresAt() || callback.equals("beforeStep") || callback.equals("open")) {
            long expiresAt = Batch5Revocation.verify(approved);
            if (context != null) {
                checked = new StepCheck(context.getStepExecution().getId(), expiresAt);
            }
        }
    }

    private static Set<String> allowed(String configured) {
        var pins = new HashSet<String>();
        for (String value : configured.split(",", -1)) {
            String pin = value.strip();
            if (!SHA256.matcher(pin).matches()) {
                throw new SecurityException(PROPERTY + "에 허용할 서명 인증서의 SHA-256 지문이 필요합니다.");
            }
            pins.add(pin.toLowerCase(Locale.ROOT));
        }
        return pins;
    }

    static Set<CodeSigner> requireAllowed(CodeSigner[] signers) {
        return requireAllowed(signers, System.getProperty(PROPERTY, ""));
    }

    private static Set<CodeSigner> requireAllowed(CodeSigner[] signers, String configured) {
        if (signers == null || signers.length == 0) {
            throw new SecurityException("서명된 Batch 5 사용자 JAR만 허용됩니다.");
        }
        Set<String> pins = allowed(configured);
        try {
            var sha256 = MessageDigest.getInstance("SHA-256");
            for (var signer : signers) {
                var chain = signer.getSignerCertPath().getCertificates();
                if (chain.isEmpty() || !(chain.get(0) instanceof X509Certificate leaf)
                        || !pins.contains(HexFormat.of().formatHex(sha256.digest(leaf.getEncoded())))) {
                    throw new SecurityException("허용되지 않은 Batch 5 사용자 JAR 서명자입니다.");
                }
                leaf.checkValidity();
                boolean[] usage = leaf.getKeyUsage();
                var extended = leaf.getExtendedKeyUsage();
                if (leaf.getBasicConstraints() >= 0 || leaf.hasUnsupportedCriticalExtension()
                        || (usage != null && !usage[0]) || (extended != null && !extended.contains(CODE_SIGNING))) {
                    throw new SecurityException("코드 서명용 인증서가 아닙니다.");
                }
            }
        } catch (GeneralSecurityException e) {
            throw new SecurityException("Batch 5 사용자 JAR 서명 인증서 검증 실패", e);
        }
        return Set.of(signers);
    }

    static void verifyContents(JarFile file, Set<CodeSigner> expected) throws IOException {
        var manifest = file.getManifest();
        if (manifest == null || manifest.getMainAttributes().getValue("Class-Path") != null) {
            throw new SecurityException("사용자 JAR의 매니페스트 누락 또는 외부 Class-Path 참조입니다.");
        }
        var entries = file.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (entry.isDirectory() || SIGNATURE.matcher(entry.getName()).matches()) {
                continue;
            }
            // JDK는 항목을 끝까지 읽은 뒤에만 서명자를 제공합니다. 보조 클래스와 리소스도 검사합니다.
            try (var input = file.getInputStream(entry)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            var signers = entry.getCodeSigners();
            if (signers == null || !expected.equals(Set.of(signers))) {
                throw new SecurityException("사용자 JAR에 서명이 없거나 서명자가 다른 항목이 있습니다.");
            }
        }
    }
}
