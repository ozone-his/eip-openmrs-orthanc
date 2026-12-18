/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/** Orthanc is called with Basic credentials unless Orthanc OAuth is switched on. */
class OrthancTokenProviderTest {

    /** Basic orthanc:orthanc */
    private static final String BASIC = "Basic b3J0aGFuYzpvcnRoYW5j";

    private HttpServer tokenServer;

    private int tokenRequests;

    private OrthancConfig config;

    @BeforeEach
    void setup() throws Exception {
        tokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tokenServer.createContext("/token", exchange -> {
            tokenRequests++;
            byte[] body = "{\"access_token\":\"abc\",\"expires_in\":300}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        tokenServer.start();

        config = new OrthancConfig();
        config.setOrthancUsername("orthanc");
        config.setOrthancPassword("orthanc");
        config.setOrthancBaseUrl("http://orthanc:8042");
    }

    @AfterEach
    void tearDown() {
        tokenServer.stop(0);
    }

    private OrthancTokenProvider provider(boolean oauthEnabled) {
        OrthancTokenProvider provider = new OrthancTokenProvider(config, oauthEnabled);
        ReflectionTestUtils.setField(
                provider,
                "tokenUrl",
                "http://127.0.0.1:" + tokenServer.getAddress().getPort() + "/token");
        ReflectionTestUtils.setField(provider, "clientId", "client");
        ReflectionTestUtils.setField(provider, "clientSecret", "secret");
        return provider;
    }

    @Test
    void shouldUseBasicCredentialsAndAskForNoTokenWhenOauthIsOff() {
        OrthancTokenProvider provider = provider(false);

        assertFalse(provider.isOauthEnabled());
        assertNull(provider.getToken());
        assertEquals(BASIC, provider.getBasicAuthHeader());

        Request request = provider.authorize(new Request.Builder().url("http://orthanc:8042/studies"))
                .build();
        assertEquals(BASIC, request.header("Authorization"));
        assertNull(request.header(OrthancTokenProvider.TOKEN_HEADER));
        assertEquals(0, tokenRequests);
    }

    @Test
    void shouldSendTheAccessTokenAndNoBasicCredentialsWhenOauthIsOn() {
        OrthancTokenProvider provider = provider(true);

        assertTrue(provider.isOauthEnabled());
        assertEquals("abc", provider.getToken());
        assertNull(provider.getBasicAuthHeader());

        Request request = provider.authorize(new Request.Builder().url("http://orthanc:8042/studies"))
                .build();
        assertEquals("abc", request.header(OrthancTokenProvider.TOKEN_HEADER));
        assertNull(request.header("Authorization"));
        assertEquals(1, tokenRequests, "the token is cached until it expires");
    }

    @Test
    void shouldBeOffUnlessConfigured() {
        assertFalse(new OrthancTokenProvider().isOauthEnabled());
    }

    @Test
    void theEnvironmentVariableOrthancOauthEnabledResolvesTheProperty() {
        StandardEnvironment environment = new StandardEnvironment();
        environment
                .getPropertySources()
                .replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Collections.<String, Object>singletonMap("ORTHANC_OAUTH_ENABLED", "true")));

        assertEquals(
                "true",
                environment.resolvePlaceholders("${" + OrthancTokenProvider.OAUTH_ENABLED_PROPERTY + ":false}"));
    }
}
