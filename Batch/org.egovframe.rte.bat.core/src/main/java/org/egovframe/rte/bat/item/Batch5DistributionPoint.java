/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner;
import org.apache.hc.core5.net.InetAddressUtils;
import org.apache.hc.core5.util.Timeout;
import org.bouncycastle.asn1.ASN1IA5String;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.DistributionPointName;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 서명과 발급 경로를 확인한 인증서에서 직접 발급기관의 전체 CRL 주소만 선택합니다. */
final class Batch5DistributionPoint {
    static final String REVALIDATE = "no-cache, no-store, max-age=0";

    private Batch5DistributionPoint() {
    }

    record Sources(URI primary, URI witness) { }

    // 발급처가 제공한 한 목록만으로는 더 최근에 발행된 목록의 존재를 알 수 없습니다.
    static Sources sources(X509Certificate certificate, String source, URI configuredWitness) {
        URI primary = source != null && source.startsWith("https://") ? URI.create(source) : null;
        List<URI> points = primary == null || configuredWitness == null ? locations(certificate) : List.of();
        if (primary == null) {
            primary = select(points, null);
        }
        if (primary == null || primary.getHost() == null) {
            throw new SecurityException("인증서에 사용할 수 있는 CRL 배포 지점이 없습니다. egovframe.batch5.crl-source 설정이 필요합니다.");
        }
        URI witness = configuredWitness == null ? select(points, primary) : configuredWitness;
        if (witness == null || sameHost(primary, witness)) {
            throw new SecurityException("발급처와 호스트가 다른 HTTPS CRL 대조처가 필요합니다. egovframe.batch5.crl-witness 설정을 확인하세요.");
        }
        return new Sources(primary, httpsReference(witness));
    }

    private static URI select(List<URI> points, URI excluded) {
        URI http = null;
        for (URI point : points) {
            if (excluded != null && sameHost(excluded, point)) {
                continue;
            }
            if ("https".equalsIgnoreCase(point.getScheme())) {
                return point;
            }
            if (http == null) {
                http = point;
            }
        }
        return http;
    }

    static boolean sameHost(URI first, URI second) {
        String host = first.getHost();
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.startsWith("[") && second.getHost().startsWith("[")) {
            try {
                return InetAddress.getByName(host).equals(InetAddress.getByName(second.getHost()));
            } catch (UnknownHostException invalid) {
                throw new SecurityException("CRL 배포 지점의 IP 주소가 올바르지 않습니다.", invalid);
            }
        }
        return host.equalsIgnoreCase(second.getHost());
    }

    private static List<URI> locations(X509Certificate certificate) {
        // 인증서 지문과 등록한 CA 경로를 먼저 대조한 뒤에만 호출합니다.
        var locations = new ArrayList<URI>();
        byte[] extension = certificate.getExtensionValue(Extension.cRLDistributionPoints.getId());
        if (extension != null) {
            var points = CRLDistPoint.getInstance(ASN1OctetString.getInstance(extension).getOctets());
            for (var point : points.getDistributionPoints()) {
                var name = point.getDistributionPoint();
                if (point.getCRLIssuer() != null || point.getReasons() != null || name == null
                        || name.getType() != DistributionPointName.FULL_NAME) {
                    continue;
                }
                for (var entry : GeneralNames.getInstance(name.getName()).getNames()) {
                    if (entry.getTagNo() == GeneralName.uniformResourceIdentifier) {
                        URI uri = URI.create(ASN1IA5String.getInstance(entry.getName()).getString());
                        if (eligible(uri)) {
                            locations.add(uri);
                        }
                    }
                }
            }
        }
        return locations;
    }

    static boolean eligible(URI uri) {
        int port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 0;
        if (port == 0 || (uri.getPort() != -1 && uri.getPort() != port) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        // IP 리터럴은 DNS 해석기를 거치지 않을 수 있어 프록시를 선택하기 전에도 확인합니다.
        if (InetAddressUtils.isIPv4(host) || host.startsWith("[")) {
            if (host.indexOf('%') >= 0) {
                return false;
            }
            try {
                var address = InetAddress.getByName(host);
                return address instanceof Inet4Address ? address.isSiteLocalAddress() : privateIPv6(address.getAddress());
            } catch (UnknownHostException invalid) {
                return false;
            }
        }
        int label = host.lastIndexOf('.') + 1;
        return label < host.length() && Character.isLetter(host.charAt(label))
                && !host.equals("localhost") && !host.endsWith(".localhost");
    }

    private static boolean privateIPv6(byte[] bytes) {
        // IPv6 ULA만 허용하며 클라우드 인스턴스용 서비스 대역은 제외합니다.
        return (bytes[0] & 0xfe) == 0xfc && !(bytes[0] == (byte) 0xfd && bytes[1] == 0
                && bytes[2] == 0x0e && bytes[3] == (byte) 0xc2);
    }

    static boolean allowedAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255;
        if (bytes.length == 16) {
            return (first & 0xe0) == 0x20 || privateIPv6(bytes);
        }
        // 공유 주소 공간(100.64/10)과 Azure 플랫폼 서비스 주소는 배포 지점으로 사용하지 않습니다.
        return first != 0 && first < 224 && !address.isLoopbackAddress() && !address.isLinkLocalAddress()
                && !(first == 100 && (bytes[1] & 0xc0) == 0x40)
                && !(first == 168 && bytes[1] == 63 && (bytes[2] & 255) == 129 && bytes[3] == 16);
    }

    // 접속에 실제로 쓰는 DNS 응답을 검사합니다. 프록시 경유 시 목적지 해석·접근 제어는 운영 프록시의 책임입니다.
    private static final class DestinationResolver extends SystemDefaultDnsResolver {
        private final String destination;

        DestinationResolver(String destination) {
            this.destination = destination;
        }

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            InetAddress[] addresses = super.resolve(host);
            if (host.equalsIgnoreCase(destination)) {
                for (var address : addresses) {
                    if (!allowedAddress(address)) {
                        throw new UnknownHostException("CRL 자동 조회에 사용할 수 없는 네트워크 주소입니다.");
                    }
                }
            }
            return addresses;
        }
    }

    static URI httpsReference(URI point) {
        if ("https".equalsIgnoreCase(point.getScheme())) {
            return point;
        }
        // 허용한 HTTP(80) 배포 지점과 같은 호스트·경로·쿼리만 HTTPS(443)로 확인합니다.
        String query = point.getRawQuery();
        return URI.create("https://" + point.getHost() + point.getRawPath() + (query == null ? "" : "?" + query));
    }

    static void checkAge(String age) throws IOException {
        if (age != null && !"0".equals(age.trim())) {
            throw new IOException("HTTPS 발급처에서 캐시된 CRL을 반환했습니다.");
        }
    }

    static byte[] download(URI uri) throws IOException {
        return download(uri, null).body();
    }

    record Response(byte[] body, String proof, String releaseKey, String releaseProof, String liveProof) { }

    static Response download(URI uri, String nonce) throws IOException {
        var connection = ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3))
                .setSocketTimeout(Timeout.ofSeconds(5)).build();
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setDefaultConnectionConfig(connection)
                .setDnsResolver(new DestinationResolver(uri.getHost())).build();
        var request = RequestConfig.custom().setAuthenticationEnabled(false).setResponseTimeout(Timeout.ofSeconds(5)).build();
        try (var client = HttpClients.custom().setConnectionManager(manager).setDefaultRequestConfig(request)
                .setRoutePlanner(new SystemDefaultRoutePlanner(ProxySelector.getDefault()))
                .disableRedirectHandling().disableAutomaticRetries().disableContentCompression()
                .disableCookieManagement().disableAuthCaching().build()) {
            var get = new HttpGet(uri);
            get.setHeader("Cache-Control", REVALIDATE);
            if (nonce != null) {
                get.setHeader("Batch-CRL-Nonce", nonce);
            }
            return client.execute(get, response -> {
                if (response.getCode() != 200 || response.getEntity() == null) {
                    get.cancel();
                    throw new IOException("CRL 조회 실패: HTTP " + response.getCode());
                }
                try {
                    if ("https".equalsIgnoreCase(uri.getScheme())) {
                        var age = response.getHeader("Age");
                        checkAge(age == null ? null : age.getValue());
                    }
                    byte[] body = Batch5Revocation.read(response.getEntity().getContent());
                    if (nonce == null) {
                        return new Response(body, null, null, null, null);
                    }
                    var proof = response.getHeader("Batch-CRL-Proof");
                    var key = response.getHeader("Batch-CRL-Release-Key");
                    var release = response.getHeader("Batch-CRL-Release-Proof");
                    var live = response.getHeader("Batch-CRL-Live-Proof");
                    return new Response(body, proof == null ? null : proof.getValue(),
                            key == null ? null : key.getValue(), release == null ? null : release.getValue(),
                            live == null ? null : live.getValue());
                } catch (IOException | SecurityException invalid) {
                    // 크기 초과 등의 실패 후 나머지 본문을 끝까지 읽지 않습니다.
                    get.cancel();
                    throw invalid;
                }
            });
        }
    }
}
