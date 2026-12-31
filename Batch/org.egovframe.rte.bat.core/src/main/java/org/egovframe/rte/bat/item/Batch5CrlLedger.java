/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/** 배포 지점이 아닌 발행 원장에서 이번 요청에 서명한 최종 확정본을 받습니다. */
final class Batch5CrlLedger {
    private static final String LEDGER = "egovframe.batch5.crl-ledger";
    private static final String KEY = "egovframe.batch5.crl-ledger-key";
    private static final String RELEASE_ROOT = "egovframe.batch5.crl-release-root";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final URI base;
    private final PublicKey key;
    private final PublicKey releaseRoot;

    Batch5CrlLedger() {
        base = URI.create(System.getProperty(LEDGER, ""));
        if (!"https".equalsIgnoreCase(base.getScheme()) || !Batch5DistributionPoint.eligible(base)
                || base.getRawQuery() != null || !base.getRawPath().endsWith("/")) {
            throw new SecurityException(LEDGER + "에 /로 끝나는 독립 발행 원장 HTTPS 주소가 필요합니다.");
        }
        key = publicKey(KEY, System.getProperty(KEY, ""));
        releaseRoot = publicKey(RELEASE_ROOT, System.getProperty(RELEASE_ROOT, ""));
        if (key.equals(releaseRoot)) {
            throw new SecurityException(RELEASE_ROOT + "에는 원장과 독립된 발행 승인 키가 필요합니다.");
        }
    }

    private static PublicKey publicKey(String name, String value) {
        try {
            byte[] encoded = Base64.getDecoder().decode(value);
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new SecurityException(name + "에 유효한 Ed25519 공개 키가 필요합니다.", invalid);
        }
    }

    private static byte[] requireProof(PublicKey signer, String message, String proof, String error)
            throws GeneralSecurityException {
        if (proof == null) {
            throw new SecurityException(error);
        }
        byte[] signature = Base64.getDecoder().decode(proof);
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(signer);
        verifier.update(message.getBytes(StandardCharsets.US_ASCII));
        if (!verifier.verify(signature)) {
            throw new SecurityException(error);
        }
        return signature;
    }

    // 복원된 키도 새 난수에 서명할 수 있습니다. 원장·키 백업과 별도로 배포된 현재 승인서만 허용합니다.
    private static void requireActive(Path activation, byte[] approval) throws IOException {
        if (!Files.isRegularFile(activation, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecurityException("CA 인증서 옆에 현재 발행 승인서(.active)가 필요합니다.");
        }
        try (var input = Files.newInputStream(activation, LinkOption.NOFOLLOW_LINKS)) {
            if (!Arrays.equals(approval, input.readNBytes(approval.length + 1))) {
                throw new SecurityException("현재 발행 승인서와 다른 CRL 또는 전용 키입니다.");
            }
        }
    }

    byte[] latest(X509Certificate issuer, Batch5DistributionPoint.Sources sources, Path activation)
            throws IOException, GeneralSecurityException {
        if (Batch5DistributionPoint.sameHost(sources.primary(), base)
                || Batch5DistributionPoint.sameHost(sources.witness(), base)) {
            throw new SecurityException(LEDGER + "는 두 배포처와 다른 호스트여야 합니다.");
        }
        var digest = MessageDigest.getInstance("SHA-256");
        String ca = HexFormat.of().formatHex(digest.digest(issuer.getEncoded()));
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String nonce = HexFormat.of().formatHex(random);
        var response = Batch5DistributionPoint.download(base.resolve(ca + ".crl"), nonce);
        // CA, 요청, 실제 응답 본문을 모두 묶어 다른 CA의 증명이나 이전 응답 전체의 재사용을 거부합니다.
        String hash = HexFormat.of().formatHex(digest.digest(response.body()));
        String request = ca + "\n" + nonce + "\n" + hash + "\n";
        requireProof(key, "egovframe-batch-crl-v1\n" + request, response.proof(),
                "이번 요청에 대한 발행 원장 증명이 없거나 올바르지 않습니다.");

        // 원장이 과거 목록에 다시 서명해도 발행 시 해당 목록에만 승인한 키를 대체할 수 없습니다.
        if (response.releaseKey() == null) {
            throw new SecurityException("CRL 발행본 전용 공개 키가 없습니다.");
        }
        String release = ca + "\n" + hash + "\n" + response.releaseKey() + "\n";
        byte[] approval = requireProof(releaseRoot, "egovframe-batch-release-v1\n" + release, response.releaseProof(),
                "발행 승인 증명이 없거나 원장 CRL과 일치하지 않습니다.");
        var active = publicKey("Batch-CRL-Release-Key", response.releaseKey());
        if (active.equals(key) || active.equals(releaseRoot)) {
            throw new SecurityException("CRL 발행본 전용 키를 원장이나 발행 승인 키로 겸용할 수 없습니다.");
        }
        // 과거 발행 승인서는 계속 유효할 수 있으므로 현재도 그 키로 응답할 수 있는지 확인합니다.
        requireProof(active, "egovframe-batch-live-v1\n" + request, response.liveProof(),
                "이번 요청에 대한 활성 발행본 증명이 없거나 올바르지 않습니다.");
        requireActive(activation, approval);
        return response.body();
    }
}
