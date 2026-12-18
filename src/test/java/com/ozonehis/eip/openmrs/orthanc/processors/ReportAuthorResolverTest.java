/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ozonehis.eip.openmrs.orthanc.config.OrthancTokenProvider;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Naming the report's author is optional and off by default. Runs against a local HTTP server
 * standing in for Orthanc's audit log and the identity provider's admin API.
 */
class ReportAuthorResolverTest {

    private static final String STUDY = "0dff9280-2375f586-1297870c-4cbd6d1c-527e36e5";

    private static final String INSTANCE = "17cc7e52-4f1a3e4d-9182f727-56e9cc71-c037892f";

    private static final String USER = "7d9f1c2e-3b4a-4c5d-8e6f-0a1b2c3d4e5f";

    private final List<String> requests = new ArrayList<>();

    private HttpServer server;

    private OrthancTokenProvider tokenProvider;

    private ReportAuthorResolver resolver;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/auth/audit-logs", exchange -> {
            requests.add(exchange.getRequestURI().toString());
            String data = Base64.getEncoder().encodeToString(("\"" + INSTANCE + "\"").getBytes(StandardCharsets.UTF_8));
            respond(exchange, "[{\"UserId\":\"" + USER + "\",\"Base64LogData\":\"" + data + "\"}]");
        });
        server.createContext("/admin/realms/test/users/" + USER, exchange -> {
            requests.add(exchange.getRequestURI().toString());
            respond(exchange, "{\"firstName\":\"Jane\",\"lastName\":\"Roe\",\"username\":\"jroe\"}");
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        tokenProvider = mock(OrthancTokenProvider.class);
        when(tokenProvider.isOauthEnabled()).thenReturn(true);
        when(tokenProvider.getToken()).thenReturn("abc");

        resolver = new ReportAuthorResolver();
        ReflectionTestUtils.setField(resolver, "orthancTokenProvider", tokenProvider);
        ReflectionTestUtils.setField(resolver, "orthancBaseUrl", base);
        ReflectionTestUtils.setField(resolver, "tokenUrl", base + "/realms/test/protocol/openid-connect/token");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldNotLookForAnAuthorByDefault() {
        assertNull(resolver.resolve(STUDY, INSTANCE));
        assertEquals(List.of(), requests);
    }

    @Test
    void shouldNameTheUploaderWhenEnabled() {
        ReflectionTestUtils.setField(resolver, "enabled", true);

        assertEquals("Jane Roe", resolver.resolve(STUDY, INSTANCE));
        assertEquals(2, requests.size());
    }

    @Test
    void shouldNotLookForAnAuthorWhenOrthancOauthIsOff() {
        ReflectionTestUtils.setField(resolver, "enabled", true);
        when(tokenProvider.isOauthEnabled()).thenReturn(false);

        assertNull(resolver.resolve(STUDY, INSTANCE));
        assertEquals(List.of(), requests);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
