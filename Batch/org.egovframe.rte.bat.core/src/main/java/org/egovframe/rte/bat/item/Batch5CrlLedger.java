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
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/** 배포 지점이 아닌 발행 원장에서 이번 요청에 서명한 최종 확정본을 받습니다. */
final class Batch5CrlLedger {
    private static final String LEDGER = "egovframe.batch5.crl-ledger";
    private static final String KEY = "egovframe.batch5.crl-ledger-key";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final URI base;
    private final PublicKey key;

    Batch5CrlLedger() {
        base = URI.create(System.getProperty(LEDGER, ""));
        if (!"https".equalsIgnoreCase(base.getScheme()) || !Batch5DistributionPoint.eligible(base)
                || base.getRawQuery() != null || !base.getRawPath().endsWith("/")) {
            throw new SecurityException(LEDGER + "에 /로 끝나는 독립 발행 원장 HTTPS 주소가 필요합니다.");
        }
        try {
            byte[] encoded = Base64.getDecoder().decode(System.getProperty(KEY, ""));
            key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new SecurityException(KEY + "에 승인한 원장의 Ed25519 공개 키가 필요합니다.", invalid);
        }
    }

    byte[] latest(X509Certificate issuer, Batch5DistributionPoint.Sources sources)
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
        String message = "egovframe-batch-crl-v1\n" + ca + "\n" + nonce + "\n"
                + HexFormat.of().formatHex(digest.digest(response.body())) + "\n";
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(message.getBytes(StandardCharsets.US_ASCII));
        if (response.proof() == null || !verifier.verify(Base64.getDecoder().decode(response.proof()))) {
            throw new SecurityException("이번 요청에 대한 발행 원장 증명이 없거나 올바르지 않습니다.");
        }
        return response.body();
    }
}
