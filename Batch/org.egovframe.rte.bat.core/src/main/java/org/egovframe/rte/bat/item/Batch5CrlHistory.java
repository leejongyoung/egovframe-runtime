/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.x509.Extension;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** 확인한 전체 CRL의 최신 발행 기준입니다. 검증 결과나 다운로드한 목록을 재사용하지 않습니다. */
final class Batch5CrlHistory implements AutoCloseable {
    private static final String DIRECTORY = "egovframe.batch5.crl-state-dir";
    private static final BigInteger UNNUMBERED = BigInteger.valueOf(-1);
    private final Path directory;
    private final Map<String, Revision> observed = new HashMap<>();
    private final Map<String, Revision> confirmed = new HashMap<>();
    private boolean inconsistent;

    Batch5CrlHistory() {
        String configured = System.getProperty(DIRECTORY);
        directory = configured == null ? Path.of(System.getProperty("user.home", ""), ".egovframe", "batch5-crl")
                : Path.of(configured);
        if (!directory.isAbsolute() || Files.isSymbolicLink(directory)) {
            throw new SecurityException(DIRECTORY + "에 신뢰할 수 있는 절대 디렉터리 경로가 필요합니다.");
        }
    }

    @FunctionalInterface
    interface InitialCheck {
        X509CRL current(X509CRL candidate) throws IOException, GeneralSecurityException;
    }

    private record Revision(long issued, BigInteger number, String digest) {
        boolean newerThan(Revision previous) {
            if (previous.number.signum() < 0) {
                return issued > previous.issued;
            }
            return issued >= previous.issued && number.compareTo(previous.number) > 0;
        }
    }

    private static String hash(byte[] data) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String scope(X509Certificate issuer) throws GeneralSecurityException {
        // 분할 목록은 이미 거부했습니다. 주소·설정 이름·CA 인증서 갱신으로 이력이 분리되지 않게 합니다.
        var key = MessageDigest.getInstance("SHA-256");
        key.update(issuer.getSubjectX500Principal().getEncoded());
        return HexFormat.of().formatHex(key.digest(issuer.getPublicKey().getEncoded()));
    }

    private static Revision revision(X509CRL crl) throws GeneralSecurityException {
        byte[] extension = crl.getExtensionValue(Extension.cRLNumber.getId());
        BigInteger number = UNNUMBERED;
        if (extension != null) {
            number = ASN1Integer.getInstance(ASN1OctetString.getInstance(extension).getOctets()).getValue();
            if (number.signum() < 0 || number.bitLength() > 160) {
                throw new SecurityException("CRL 번호가 올바르지 않습니다.");
            }
        }
        return new Revision(crl.getThisUpdate().getTime(), number, hash(crl.getTBSCertList()));
    }

    void observe(X509Certificate issuer, X509CRL crl, InitialCheck check) throws GeneralSecurityException, IOException {
        String scope = scope(issuer);
        var revision = revision(crl);
        // 서명·유효기간만으로는 아직 본 적 없는 CRL의 최신성을 판단할 수 없습니다.
        if (Files.notExists(directory.resolve(scope), LinkOption.NOFOLLOW_LINKS)) {
            X509CRL current = check.current(crl);
            if (current != crl && !revision.digest.equals(hash(current.getTBSCertList()))) {
                throw new SecurityException("HTTPS 발급처의 최신 CRL과 일치하지 않습니다.");
            }
            confirmed.put(scope, revision);
        }
        var previous = observed.putIfAbsent(scope, revision);
        if (previous != null && !previous.equals(revision)) {
            inconsistent = true;
            if (revision.newerThan(previous)) {
                observed.put(scope, revision);
            }
        }
    }

    void corroborate(X509Certificate issuer, X509CRL reference, String source, String origin)
            throws GeneralSecurityException {
        String scope = scope(issuer);
        var primary = observed.get(scope);
        var other = revision(reference);
        if (primary.equals(other)) {
            return;
        }
        if (other.newerThan(primary)) {
            // 다음 요청에서 두 지점이 모두 과거 버전을 반환해도 방금 확인한 최신 발행 기준을 유지합니다.
            observed.put(scope, other);
            confirmed.put(scope, other);
            throw new SecurityException("과거 CRL 재전송: " + source + "의 CRL이 " + origin + "보다 오래됐습니다.");
        }
        if (primary.newerThan(other)) {
            throw new SecurityException("과거 CRL 재전송: " + origin + "의 CRL이 " + source + "보다 오래됐습니다.");
        }
        throw new SecurityException("과거 CRL 재전송 또는 " + source + " 및 " + origin + "의 발행 정보 충돌입니다.");
    }

    // 폐기로 실행을 거부해도 관찰한 최신 기준은 남깁니다. 통신과 PKIX 검증 중에는 잠그지 않습니다.
    @Override
    public void close() throws IOException, GeneralSecurityException {
        if (observed.isEmpty()) {
            return;
        }
        Files.createDirectories(directory);
        synchronized (Batch5CrlHistory.class) {
            try (var channel = FileChannel.open(directory.resolve("history.lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); var lock = channel.lock()) {
                for (var entry : observed.entrySet()) {
                    if (!advance(entry.getKey(), entry.getValue())) {
                        inconsistent = true;
                    }
                }
            } catch (OverlappingFileLockException busy) {
                throw new SecurityException("CRL 이력을 잠글 수 없습니다.", busy);
            }
        }
        if (inconsistent) {
            throw new SecurityException("과거 CRL 재전송 또는 동일 발급기관의 발행 정보 불일치입니다.");
        }
    }

    private boolean advance(String issuer, Revision revision) throws IOException, GeneralSecurityException {
        Path scope = directory.resolve(issuer);
        Path file = scope.resolve("latest");
        if (Files.notExists(scope, LinkOption.NOFOLLOW_LINKS)) {
            // 조회 후 잠금을 얻기 전에 이력이 사라진 경우에도 미확인 목록으로 초기화하지 않습니다.
            if (!revision.equals(confirmed.get(issuer))) {
                throw new SecurityException("검증 중 CRL 이력이 유실됐습니다.");
            }
            Files.createDirectory(scope);
        } else {
            // 기존 발급기관의 파일 유실·손상을 첫 방문으로 간주하지 않습니다.
            if (Files.isSymbolicLink(scope) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new SecurityException("기존 CRL 이력을 읽을 수 없습니다.");
            }
            var previous = read(file);
            if (revision.equals(previous)) {
                return true;
            }
            if (!revision.newerThan(previous)) {
                return false;
            }
        }
        String body = revision.issued + ":" + revision.number + ":" + revision.digest;
        var encoded = StandardCharsets.US_ASCII.encode(body + ":" + checksum(file, body));
        Path temp = Files.createTempFile(scope, "latest-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                while (encoded.hasRemaining()) {
                    channel.write(encoded);
                }
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        return true;
    }

    private static String checksum(Path file, String body) throws GeneralSecurityException {
        return hash((file.getParent().getFileName() + ":" + body).getBytes(StandardCharsets.US_ASCII));
    }

    private static Revision read(Path file) throws IOException, GeneralSecurityException {
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            String data = new String(input.readNBytes(256), StandardCharsets.US_ASCII);
            String[] parts = data.split(":", -1);
            if (data.length() >= 256 || parts.length != 4
                    || !parts[3].equals(checksum(file, data.substring(0, data.lastIndexOf(':'))))) {
                throw new SecurityException("CRL 이력이 손상됐습니다.");
            }
            return new Revision(Long.parseLong(parts[0]), new BigInteger(parts[1]), parts[2]);
        }
    }
}
