/*
 * Copyright 2009-2026 MOIS(Ministry of the Interior and Safety).
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.egovframe.rte.bat.item;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Batch5DistributionPointTest {
    @Test
    void acceptStandardPortsAndPrivateUnicastDestinations() throws UnknownHostException {
        for (String host : List.of("10.11.12.13", "172.16.1.2", "192.168.0.5", "[fd12:3456::5]")) {
            assertTrue(Batch5DistributionPoint.eligible(URI.create("http://" + host + ":80/sign.crl")), host);
            assertTrue(Batch5DistributionPoint.allowedAddress(InetAddress.getByName(host)), host);
        }
        for (String host : List.of("pki", "ca.internal", "crl.local", "crl.example.org")) {
            assertTrue(Batch5DistributionPoint.eligible(URI.create("https://" + host + ":443/sign.crl")), host);
        }
    }

    @Test
    void rejectLocalServicesAsLiteralsAndDnsAnswers() throws UnknownHostException {
        for (String host : List.of("127.0.0.1", "0.0.0.0", "169.254.169.254", "100.100.100.200", "168.63.129.16",
                "224.0.0.1", "[::]", "[::1]", "[::ffff:127.0.0.1]", "[fe80::1]", "[fd00:ec2::254]", "[ff02::1]")) {
            assertFalse(Batch5DistributionPoint.eligible(URI.create("http://" + host + "/sign.crl")), host);
            assertFalse(Batch5DistributionPoint.allowedAddress(InetAddress.getByName(host)), host);
        }
        for (String uri : List.of("file:///tmp/list.crl", "http://127.1/", "http://localhost/", "http://ca.localhost/",
                "http://ca.internal:443/", "https://ca.internal:80/", "http://user@ca.internal/", "http://pki/#frag")) {
            assertFalse(Batch5DistributionPoint.eligible(URI.create(uri)), uri);
        }
    }
}
