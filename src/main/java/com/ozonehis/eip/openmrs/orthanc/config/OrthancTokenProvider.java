/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How this bridge authenticates to Orthanc.
 *
 * <p>By default, with the Basic credentials of {@link OrthancConfig}, as an {@code Authorization}
 * header. When {@value #OAUTH_ENABLED_PROPERTY} is true (environment variable {@code
 * ORTHANC_OAUTH_ENABLED}), for an Orthanc that sits behind its authorization plugin, with an OAuth2
 * client-credentials access token sent as a {@code token} header instead.
 */
@Slf4j
@Component
public class OrthancTokenProvider {

    public static final String OAUTH_ENABLED_PROPERTY = "orthanc.oauth.enabled";

    /** Header the Orthanc authorization plugin reads the access token from. */
    public static final String TOKEN_HEADER = "token";

    @Value("${oauth.access.token.uri:${OAUTH_ACCESS_TOKEN_URL:}}")
    private String tokenUrl;

    @Value("${oauth.client.id:}")
    private String clientId;

    @Value("${oauth.client.secret:}")
    private String clientSecret;

    @Value("${" + OAUTH_ENABLED_PROPERTY + ":false}")
    private boolean oauthEnabled;

    @Autowired
    private OrthancConfig orthancConfig;

    private String cachedToken;
    private long tokenExpiryMs;

    public OrthancTokenProvider() {}

    public OrthancTokenProvider(OrthancConfig orthancConfig, boolean oauthEnabled) {
        this.orthancConfig = orthancConfig;
        this.oauthEnabled = oauthEnabled;
    }

    public boolean isOauthEnabled() {
        return oauthEnabled;
    }

    /** The access token for the {@code token} header, or null when Orthanc OAuth is off. */
    public String getToken() {
        if (!oauthEnabled) {
            return null;
        }
        if (cachedToken == null || System.currentTimeMillis() >= tokenExpiryMs) {
            refreshToken();
        }
        return cachedToken;
    }

    /** The Basic {@code Authorization} header value, or null when Orthanc OAuth is on. */
    public String getBasicAuthHeader() {
        return oauthEnabled ? null : orthancConfig.authHeader();
    }

    /**
     * Puts the credentials on a request to Orthanc: the {@code token} header when Orthanc OAuth is
     * on and a token could be obtained, otherwise the Basic {@code Authorization} header.
     */
    public Request.Builder authorize(Request.Builder request) {
        String token = getToken();
        if (token != null) {
            return request.header(TOKEN_HEADER, token);
        }
        return request.header("Authorization", orthancConfig.authHeader());
    }

    private void refreshToken() {
        try {
            OkHttpClient client = new OkHttpClient();
            Request request = new Request.Builder()
                    .url(tokenUrl)
                    .post(new FormBody.Builder()
                            .add("grant_type", "client_credentials")
                            .add("client_id", clientId)
                            .add("client_secret", clientSecret)
                            .build())
                    .build();

            Response response = client.newCall(request).execute();
            if (response.isSuccessful()) {
                String body = response.body().string();
                Map tokenMap = new ObjectMapper().readValue(body, Map.class);
                cachedToken = (String) tokenMap.get("access_token");
                int expiresIn = (Integer) tokenMap.get("expires_in");
                // Refresh 30 seconds before expiry
                tokenExpiryMs = System.currentTimeMillis() + ((expiresIn - 30) * 1000L);
                log.info("Successfully obtained Orthanc OAuth token, expires in {}s", expiresIn);
            } else {
                log.error("Failed to get OAuth token: {}", response.code());
            }
        } catch (IOException e) {
            log.error("Error refreshing OAuth token: {}", e.getMessage());
        }
    }
}
