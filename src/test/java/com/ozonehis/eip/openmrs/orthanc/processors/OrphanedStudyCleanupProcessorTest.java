/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ozonehis.eip.openmrs.orthanc.config.OrthancConfig;
import com.ozonehis.eip.openmrs.orthanc.config.OrthancTokenProvider;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsAttachmentHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsDiagnosticReportHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsObsHandler;
import com.ozonehis.eip.openmrs.orthanc.repository.ProcessedStudyRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.apache.camel.Exchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * A study is cleaned up only when Orthanc says it does not exist. Runs against a local HTTP server
 * standing in for Orthanc.
 */
class OrphanedStudyCleanupProcessorTest {

    private static final String STUDY = "0dff9280-2375f586-1297870c-4cbd6d1c-527e36e5";

    private static final String RESULT = "5b1f1e5e-7c4a-4c62-9a0b-4d1c2f3a6b7e";

    /** Basic orthanc:orthanc */
    private static final String BASIC = "Basic b3J0aGFuYzpvcnRoYW5j";

    private final List<String> authorizations = new ArrayList<>();

    private int status = 200;

    private HttpServer server;

    private ProcessedStudyRepository repository;

    private OpenmrsDiagnosticReportHandler reportHandler;

    private OrphanedStudyCleanupProcessor processor;

    private Exchange exchange;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/studies/" + STUDY, httpExchange -> {
            authorizations.add(httpExchange.getRequestHeaders().getFirst("Authorization"));
            httpExchange.sendResponseHeaders(status, -1);
            httpExchange.close();
        });
        server.start();

        OrthancConfig config = new OrthancConfig();
        config.setOrthancUsername("orthanc");
        config.setOrthancPassword("orthanc");

        ProcessedStudyRepository.TrackedStudy tracked = new ProcessedStudyRepository.TrackedStudy();
        tracked.orthancStudyId = STUDY;
        tracked.patientUuid = "866f25bf-d930-4886-9332-75443047e38e";
        tracked.diagnosticReportUuid = RESULT;
        repository = mock(ProcessedStudyRepository.class);
        when(repository.findAllTracked()).thenReturn(Collections.singletonList(tracked));

        reportHandler = mock(OpenmrsDiagnosticReportHandler.class);
        OpenmrsObsHandler obsHandler = mock(OpenmrsObsHandler.class);
        when(obsHandler.getObsByPatientUUIDAndConceptUUID(any(), anyString(), any()))
                .thenReturn(Collections.emptyList());

        processor = new OrphanedStudyCleanupProcessor();
        ReflectionTestUtils.setField(processor, "processedStudyRepository", repository);
        ReflectionTestUtils.setField(processor, "openmrsDiagnosticReportHandler", reportHandler);
        ReflectionTestUtils.setField(processor, "orthancTokenProvider", new OrthancTokenProvider(config, false));
        ReflectionTestUtils.setField(processor, "openmrsAttachmentHandler", mock(OpenmrsAttachmentHandler.class));
        ReflectionTestUtils.setField(processor, "openmrsObsHandler", obsHandler);
        ReflectionTestUtils.setField(
                processor,
                "orthancBaseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort());

        exchange = mock(Exchange.class, RETURNS_DEEP_STUBS);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldKeepAStudyThatOrthancStillHas() throws Exception {
        processor.process(exchange);

        assertEquals(List.of(BASIC), authorizations, "Orthanc is asked with its Basic credentials");
        verify(reportHandler, never()).deleteResult(anyString());
        verify(repository, never()).delete(anyString());
    }

    @Test
    void shouldCleanUpAStudyThatOrthancNoLongerHas() throws Exception {
        status = 404;

        processor.process(exchange);

        verify(reportHandler).deleteResult(RESULT);
        verify(repository).delete(STUDY);
    }

    @Test
    void shouldNotCleanUpWhenOrthancRefusesTheCredentialsOrFails() throws Exception {
        for (int answer : new int[] {401, 403, 500}) {
            status = answer;

            processor.process(exchange);
        }

        verify(reportHandler, never()).deleteResult(anyString());
        verify(repository, never()).delete(anyString());
    }
}
