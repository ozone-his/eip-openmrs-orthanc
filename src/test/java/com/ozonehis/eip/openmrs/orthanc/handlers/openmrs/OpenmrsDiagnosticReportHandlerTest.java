/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.handlers.openmrs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ozonehis.eip.openmrs.orthanc.config.OpenmrsConfig;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Where a report goes when its order cannot be found. Runs against a local HTTP server standing in
 * for OpenMRS.
 */
class OpenmrsDiagnosticReportHandlerTest {

    private static final String PATIENT = "866f25bf-d930-4886-9332-75443047e38e";

    private static final String NOTE_CONCEPT = "c1d2e3f4-0001-4000-8000-000000000001";

    private static final String SR_INSTANCE = "17cc7e52-4f1a3e4d-9182f727-56e9cc71-c037892f";

    private final List<JsonNode> created = new ArrayList<>();

    private int requests;

    private HttpServer server;

    private OpenmrsDiagnosticReportHandler handler;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openmrs/ws/rest/v1/obs", exchange -> {
            requests++;
            String answer = "{\"results\":[]}";
            if ("POST".equals(exchange.getRequestMethod())) {
                created.add(new ObjectMapper().readTree(exchange.getRequestBody()));
                answer = "{\"uuid\":\"5b1f1e5e-7c4a-4c62-9a0b-4d1c2f3a6b7e\"}";
            }
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        OpenmrsConfig config = mock(OpenmrsConfig.class);
        when(config.authHeader()).thenReturn("Basic dGVzdDp0ZXN0");

        handler = new OpenmrsDiagnosticReportHandler();
        ReflectionTestUtils.setField(handler, "openmrsConfig", config);
        ReflectionTestUtils.setField(
                handler,
                "openmrsBaseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/openmrs");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldNotRecordAReportWithoutAnOrderWhenNoNoteConceptIsSet() throws Exception {
        assertNull(handler.updateDiagnosticReportWithSR(null, PATIENT, "Report: Chest PA.", null, null, SR_INSTANCE));

        assertEquals(0, requests);
    }

    @Test
    void shouldRecordAReportWithoutAnOrderUnderTheNoteConcept() throws Exception {
        ReflectionTestUtils.setField(handler, "studyNoteConcept", NOTE_CONCEPT);

        assertEquals(
                "5b1f1e5e-7c4a-4c62-9a0b-4d1c2f3a6b7e",
                handler.updateDiagnosticReportWithSR(null, PATIENT, "Report: Chest PA.", null, null, SR_INSTANCE));

        assertEquals(1, created.size());
        assertEquals(NOTE_CONCEPT, created.get(0).path("concept").asText());
        assertEquals("Report: Chest PA.", created.get(0).path("value").asText());
        assertEquals("orthanc-sr:" + SR_INSTANCE, created.get(0).path("comment").asText());
    }
}
