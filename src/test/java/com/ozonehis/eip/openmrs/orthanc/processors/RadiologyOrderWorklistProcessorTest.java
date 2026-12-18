/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.ozonehis.eip.openmrs.orthanc.RadiologyConcepts;
import com.ozonehis.eip.openmrs.orthanc.handlers.orthanc.OrthancWorklistHandler;
import com.ozonehis.eip.openmrs.orthanc.repository.ProcessedRadiologyOrderRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Runs the processor against a local HTTP server standing in for OpenMRS, so the assertions are on
 * the Task query that actually goes over the wire, and on the pages of the ServiceRequest search it
 * actually reads.
 */
class RadiologyOrderWorklistProcessorTest {

    /** Made-up concept uuids: an X-ray with no mapped modality, and one mapped to US. */
    private static final String XRAY = "a1b2c3d4-0001-4000-8000-000000000001";

    private static final String ULTRASOUND = "a1b2c3d4-0002-4000-8000-000000000002";

    private static final String SERVICE_REQUEST_ID = "5f0c9b52-2c8e-4a39-9d2f-8a1b3c4d5e6f";

    private static final String OTHER_SERVICE_REQUEST_ID = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d";

    private static final String PATIENT_ID = "9b1f2c3d-4e5f-4a6b-8c7d-0e1f2a3b4c5d";

    /** A lab order concept: active, in the window, not radiology. */
    private static final String LAB_CONCEPT = "1015AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    /**
     * What OpenMRS FHIR2 writes as a next link: the server base it believes it has (here a public
     * host the bridge cannot use) plus the cached-search query.
     */
    private static final String FOREIGN_BASE = "https://emr.example.org/openmrs/ws/fhir2/R4";

    private final List<String> pageQueries = new ArrayList<>();

    /** Raw query of each ServiceRequest search that reached the server. */
    private final List<String> searchQueries = new ArrayList<>();

    /** When set, the ServiceRequest search answers with this HTTP status and no body. */
    private int searchStatus = 200;

    /** Serves page n (1-based) of the ServiceRequest search when set; null serves the single page. */
    private IntFunction<String> pages;

    private HttpServer server;

    private final List<String> taskQueries = new ArrayList<>();

    private String taskBundle;

    private String srConcept = XRAY;

    private String srText = "Chest X-ray";

    /** Extra members of the ServiceRequest JSON (the requester), and of the Patient. */
    private String srRequester = "";

    private String patientExtras = "";

    /** Practitioner served at /Practitioner/<id>; null answers 500. */
    private String practitioner;

    private OrthancWorklistHandler orthancWorklistHandler;

    private RadiologyOrderWorklistProcessor processor;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openmrs/ws/fhir2/R4/ServiceRequest", exchange -> {
            searchQueries.add(exchange.getRequestURI().getRawQuery());
            if (searchStatus != 200) {
                exchange.sendResponseHeaders(searchStatus, -1);
                exchange.close();
                return;
            }
            respond(
                    exchange,
                    pages != null
                            ? pages.apply(1)
                            : bundleOf(
                                    new String[] {serviceRequest(SERVICE_REQUEST_ID, srConcept, srText, srRequester)},
                                    null));
        });
        // Where a next link leads once rebased: /ws/fhir2/R4?_getpages=...&_getpagesoffset=<n*100>
        server.createContext("/openmrs/ws/fhir2/R4", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            pageQueries.add(query);
            int offset = Integer.parseInt(query.replaceAll(".*_getpagesoffset=(\\d+).*", "$1"));
            respond(exchange, pages.apply(offset / RadiologyOrderWorklistProcessor.PAGE_SIZE + 1));
        });
        server.createContext("/openmrs/ws/fhir2/R4/Patient/", exchange -> {
            if (patientExtras == null) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            respond(exchange, patient(patientExtras));
        });
        server.createContext("/openmrs/ws/fhir2/R4/Practitioner/", exchange -> {
            if (practitioner == null) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            respond(exchange, practitioner);
        });
        server.createContext("/openmrs/ws/fhir2/R4/Task", exchange -> {
            taskQueries.add(exchange.getRequestURI().getRawQuery());
            respond(exchange, taskBundle);
        });
        server.start();

        orthancWorklistHandler = mock(OrthancWorklistHandler.class);
        processor = new RadiologyOrderWorklistProcessor();
        ReflectionTestUtils.setField(
                processor,
                "openmrsBaseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/openmrs");
        ReflectionTestUtils.setField(processor, "openmrsUsername", "admin");
        ReflectionTestUtils.setField(processor, "openmrsPassword", "secret");
        ReflectionTestUtils.setField(processor, "radiologyConcepts", concepts(XRAY + "," + ULTRASOUND, null));
        // Most tests below are about the gated flow; the ungated default has its own tests.
        ReflectionTestUtils.setField(processor, "paymentGateEnabled", true);
        ReflectionTestUtils.setField(processor, "orthancWorklistHandler", orthancWorklistHandler);
        ReflectionTestUtils.setField(
                processor, "processedRadiologyOrderRepository", mock(ProcessedRadiologyOrderRepository.class));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldSearchTasksWithTypedServiceRequestReference() throws Exception {
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEquals(List.of("based-on=ServiceRequest/" + SERVICE_REQUEST_ID), taskQueries);
        verify(orthancWorklistHandler)
                .createWorklistEntry(anyString(), anyString(), anyString(), anyString(), eq("DX"), any(), any(), any());
    }

    @Test
    void shouldScheduleAnXrayWithTheConfiguredXrayModality() throws Exception {
        // DX is the default for an order of no recognised modality, and it is configurable.
        ReflectionTestUtils.setField(processor, "radiologyConcepts", concepts(XRAY, "cr"));
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        verify(orthancWorklistHandler)
                .createWorklistEntry(anyString(), anyString(), anyString(), anyString(), eq("CR"), any(), any(), any());
    }

    @Test
    void shouldFollowNextLinksToAPaidXrayBeyondTheFirstPage() throws Exception {
        useOneSearch();
        // A full first page of lab orders, the paid X-ray on page three. Reading only the first
        // page would leave the X-ray waiting until the orders before it left the seven-day window.
        pages = page -> page < 3
                ? labPage(page, FOREIGN_BASE + "?_getpages=abc&_getpagesoffset=" + page * 100 + "&_count=100")
                : bundleOf(new String[] {serviceRequest(SERVICE_REQUEST_ID, XRAY, "Chest X-ray")}, null);
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEquals(
                List.of("_getpages=abc&_getpagesoffset=100&_count=100", "_getpages=abc&_getpagesoffset=200&_count=100"),
                pageQueries,
                "both next links are followed, and rebased onto openmrsBaseUrl rather than the host they name");
        assertEquals(List.of("based-on=ServiceRequest/" + SERVICE_REQUEST_ID), taskQueries);
        verify(orthancWorklistHandler)
                .createWorklistEntry(anyString(), anyString(), anyString(), anyString(), eq("DX"), any(), any(), any());
    }

    @Test
    void shouldStopWhenANextLinkRepeatsAPageAlreadyRead() throws Exception {
        useOneSearch();
        // Page 2 links back to itself: read once, then stop - and its X-ray is still scheduled.
        pages = page -> page == 1
                ? labPage(page, FOREIGN_BASE + "?_getpages=abc&_getpagesoffset=100&_count=100")
                : bundleOf(
                        new String[] {serviceRequest(SERVICE_REQUEST_ID, XRAY, "Chest X-ray")},
                        FOREIGN_BASE + "?_getpages=abc&_getpagesoffset=100&_count=100");
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEquals(1, pageQueries.size());
        verify(orthancWorklistHandler)
                .createWorklistEntry(anyString(), anyString(), anyString(), anyString(), eq("DX"), any(), any(), any());
    }

    @Test
    void shouldStopFollowingNextLinksAfterTheMaximumPageCount() throws Exception {
        useOneSearch();
        // A server that never stops offering a next page: the poll reads MAX_PAGES and returns.
        pages = page -> labPage(page, FOREIGN_BASE + "?_getpages=abc&_getpagesoffset=" + page * 100 + "&_count=100");

        processor.process(null);

        assertEquals(RadiologyOrderWorklistProcessor.MAX_PAGES - 1, pageQueries.size());
        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void shouldTreatAFailedLaterPageAsAFailedSearchNotAsFewerOrders() throws Exception {
        // The X-ray is on page 1; page 2 is a 404. The search failed: nothing is examined, so no
        // order is judged against a partial answer, and the poll ends without an exception.
        useOneSearch();
        pages = page -> bundleOf(
                new String[] {serviceRequest(SERVICE_REQUEST_ID, XRAY, "Chest X-ray")},
                "http://127.0.0.1:1/openmrs/ws/fhir2/R4/Nowhere?_getpages=gone");
        server.createContext("/openmrs/ws/fhir2/R4/Nowhere", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEquals(List.of(), taskQueries);
        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void shouldTreatAFailedSearchAsAFailureNotAsNoOrders() throws Exception {
        searchStatus = 500;

        RadiologyOrderWorklistProcessor.OrderSearchException failure = assertThrows(
                RadiologyOrderWorklistProcessor.OrderSearchException.class,
                () -> processor.searchRadiologyOrders("2026-11-15T00:00:00Z"));
        assertEquals("IOException: HTTP 500", failure.getMessage());

        // and the poll itself neither throws nor schedules anything
        processor.process(null);
        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void shouldAskOnlyForImagingOrdersInTheSevenDayWindow() throws Exception {
        List<String> configured = new ArrayList<>(List.of(XRAY));
        for (int i = 10; i < 34; i++) {
            configured.add("a1b2c3d4-00" + i + "-4000-8000-0000000000" + i);
        }
        ReflectionTestUtils.setField(processor, "radiologyConcepts", concepts(String.join(",", configured), null));
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        // 25 configured uuids: two searches of at most 20, together every radiology concept once
        assertEquals(2, searchQueries.size());
        List<String> asked = new ArrayList<>();
        for (String query : searchQueries) {
            assertTrue(
                    query.matches(
                            "code=[0-9a-f,-]+&_lastUpdated=gt\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ&_count=100"),
                    query);
            String[] codes =
                    query.substring("code=".length(), query.indexOf('&')).split(",");
            assertTrue(codes.length <= RadiologyOrderWorklistProcessor.CODES_PER_SEARCH);
            asked.addAll(List.of(codes));
            String since = query.replaceAll(".*_lastUpdated=gt([^&]+)&.*", "$1");
            Instant sevenDaysAgo = Instant.now().minus(7, ChronoUnit.DAYS);
            assertTrue(Math.abs(Instant.parse(since).until(sevenDaysAgo, ChronoUnit.SECONDS)) < 60, since);
        }
        assertEquals(new java.util.HashSet<>(configured), new java.util.HashSet<>(asked));
        assertEquals(configured.size(), asked.size());
        // the same order answered by both searches is scheduled once
        verify(orthancWorklistHandler, times(1))
                .createWorklistEntry(anyString(), anyString(), anyString(), anyString(), eq("DX"), any(), any(), any());
    }

    @Test
    void shouldGiveTheHttpClientAnExplicitReadTimeout() {
        okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) ReflectionTestUtils.getField(processor, "httpClient");
        assertEquals(120_000, client.readTimeoutMillis());

        processor.setReadTimeoutSeconds(30);

        client = (okhttp3.OkHttpClient) ReflectionTestUtils.getField(processor, "httpClient");
        assertEquals(30_000, client.readTimeoutMillis());
    }

    /** One search only (the uuid list fits in one), so page requests are not repeated per search. */
    private void useOneSearch() {
        ReflectionTestUtils.setField(processor, "radiologyConcepts", concepts(XRAY, null));
    }

    /** The given concept list, with {@link #ULTRASOUND} mapped to US. */
    private static RadiologyConcepts concepts(String uuids, String fallbackModality) {
        return new RadiologyConcepts(
                uuids, ULTRASOUND + ":US", fallbackModality, null, null, Duration.ofMinutes(10), Clock.systemUTC());
    }

    // ---- The payment gate is optional, and off by default ----

    @Test
    void shouldCreateAnEntryWithoutAskingForATaskWhenThePaymentGateIsOff() throws Exception {
        ReflectionTestUtils.setField(processor, "paymentGateEnabled", false);
        taskBundle = bundleOf();

        processor.process(null);

        assertEquals(List.of(), taskQueries, "no Task is looked up when the gate is off");
        verify(orthancWorklistHandler)
                .createWorklistEntry(anyString(), anyString(), anyString(), anyString(), eq("DX"), any(), any(), any());
    }

    @Test
    void shouldLeaveThePaymentGateOffUnlessConfigured() {
        assertEquals(false, ReflectionTestUtils.getField(new RadiologyOrderWorklistProcessor(), "paymentGateEnabled"));
    }

    @Test
    void shouldWaitForAnAcceptedTaskWhenThePaymentGateIsOn() throws Exception {
        taskBundle = bundleOf();

        processor.process(null);

        assertEquals(List.of("based-on=ServiceRequest/" + SERVICE_REQUEST_ID), taskQueries);
        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    // ---- No radiology concept configured: nothing is searched, nothing is scheduled ----

    @Test
    void shouldNotSearchOrScheduleAnythingWhenNoRadiologyConceptIsConfigured() throws Exception {
        ReflectionTestUtils.setField(processor, "radiologyConcepts", new RadiologyConcepts());
        ReflectionTestUtils.setField(processor, "paymentGateEnabled", false);

        processor.process(null);

        assertEquals(List.of(), searchQueries);
        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void shouldRebaseNextLinksOntoTheOpenmrsBaseUrl() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/openmrs";

        assertEquals(
                base + "/ws/fhir2/R4?_getpages=abc&_getpagesoffset=100",
                processor.rebaseOnOpenmrs(
                        "https://emr.example.org/openmrs/ws/fhir2/R4?_getpages=abc&_getpagesoffset=100"));
        assertEquals(
                base + "/ws/fhir2/R4?_getpages=abc",
                processor.rebaseOnOpenmrs("http://openmrs:8080/openmrs/ws/fhir2/R4?_getpages=abc"));
        assertEquals(
                base + "/ws/fhir2/R4?_getpages=abc", processor.rebaseOnOpenmrs("/openmrs/ws/fhir2/R4?_getpages=abc"));
        assertEquals(base + "/ws/fhir2/R4?_getpages=abc", processor.rebaseOnOpenmrs("?_getpages=abc"));
    }

    @Test
    void shouldNotCreateWorklistEntryWhenOnlyAnotherOrdersTaskIsAccepted() throws Exception {
        taskBundle = bundleOf(acceptedTask("t-other", OTHER_SERVICE_REQUEST_ID));

        processor.process(null);

        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void shouldScheduleAnUltrasoundOrderWithModalityUs() throws Exception {
        // The modality mapped to the concept wins: nothing in this name says ultrasound.
        srConcept = ULTRASOUND;
        srText = "Abdominal sonography";
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        verify(orthancWorklistHandler)
                .createWorklistEntry(
                        anyString(),
                        anyString(),
                        anyString(),
                        eq("Abdominal sonography"),
                        eq("US"),
                        any(),
                        any(),
                        any());
    }

    // ---- Birth date, sex and prescriber on the worklist entry ----

    private void assertEntry(String name, String birthDate, String sex, String physician) throws Exception {
        verify(orthancWorklistHandler)
                .createWorklistEntry(
                        eq("ID-0001"),
                        eq(name),
                        eq("5F0C9B522C8E"),
                        eq("Chest X-ray"),
                        eq("DX"),
                        eq(birthDate),
                        eq(sex),
                        eq(physician));
    }

    @Test
    void shouldSendAFullBirthDateTheSexAndThePractitionersName() throws Exception {
        patientExtras = "\"birthDate\":\"1984-03-07\",\"gender\":\"female\",";
        srRequester = "\"requester\":{\"reference\":\"Practitioner/p-1\",\"display\":\"Ignored Display\"},";
        practitioner = "{\"resourceType\":\"Practitioner\",\"name\":[{\"family\":\"Roe\",\"given\":[\"Richard\"]}]}";
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        // PatientName (Family^Given as before) and the accession are exactly what they were
        assertEntry("Doe^Jane", "19840307", "F", "Roe^Richard");
    }

    @Test
    void shouldUseTheFirstDayOfThePeriodForAYearOnlyBirthDate() throws Exception {
        patientExtras = "\"birthDate\":\"1966\",\"gender\":\"male\",";
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEntry("Doe^Jane", "19660101", "M", null);
    }

    @Test
    void shouldOmitBirthDateAndSexWhenThePatientHasNone() throws Exception {
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEntry("Doe^Jane", null, null, null);
    }

    @Test
    void shouldFallBackToTheRequesterDisplayWhenThePractitionerCannotBeRead() throws Exception {
        srRequester = "\"requester\":{\"reference\":\"Practitioner/p-1\",\"display\":\"Richard ROE\"},";
        practitioner = null; // HTTP 500
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEntry("Doe^Jane", null, null, "Richard ROE");
    }

    @Test
    void shouldFallBackToTheRequesterDisplayWhenThePractitionerHasNoName() throws Exception {
        srRequester = "\"requester\":{\"reference\":\"Practitioner/p-1\",\"display\":\"Richard ROE\"},";
        practitioner = "{\"resourceType\":\"Practitioner\"}";
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEntry("Doe^Jane", null, null, "Richard ROE");
    }

    @Test
    void shouldUseTheDisplayAloneWhenTheRequesterHasNoReference() throws Exception {
        srRequester = "\"requester\":{\"display\":\"Dr Jane Roe\"},";
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEntry("Doe^Jane", null, null, "Dr Jane Roe");
    }

    @Test
    void shouldOmitThePhysicianWhenTheOrderHasNoRequester() throws Exception {
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        assertEntry("Doe^Jane", null, null, null);
    }

    @Test
    void shouldNotCreateAnEntryWhenThePatientCannotBeReadAsBefore() throws Exception {
        // The patient is read for the name and identifier the entry cannot do without; the same
        // read gives the birth date and sex.
        patientExtras = null; // HTTP 500
        taskBundle = bundleOf(acceptedTask("t-mine", SERVICE_REQUEST_ID));

        processor.process(null);

        verify(orthancWorklistHandler, never())
                .createWorklistEntry(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/fhir+json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String serviceRequest(String id, String concept, String text) {
        return serviceRequest(id, concept, text, "");
    }

    private static String serviceRequest(String id, String concept, String text, String requester) {
        return "{\"resourceType\":\"ServiceRequest\",\"id\":\"" + id + "\","
                + "\"status\":\"active\",\"authoredOn\":\"2026-09-24T08:00:00+00:00\","
                + "\"code\":{\"text\":\"" + text + "\",\"coding\":[{\"code\":\"" + concept + "\"}]},"
                + requester
                + "\"subject\":{\"reference\":\"Patient/" + PATIENT_ID + "\"}}";
    }

    /** A full page of PAGE_SIZE active lab orders, linking to {@code next}. */
    private static String labPage(int page, String next) {
        String[] labOrders = new String[RadiologyOrderWorklistProcessor.PAGE_SIZE];
        for (int i = 0; i < labOrders.length; i++) {
            String id = String.format("%08d-0000-4000-8000-%012d", page, i);
            labOrders[i] = serviceRequest(id, LAB_CONCEPT, "Hemoglobin");
        }
        return bundleOf(labOrders, next);
    }

    private static String patient(String extras) {
        return "{\"resourceType\":\"Patient\",\"id\":\"" + PATIENT_ID + "\"," + extras
                + "\"identifier\":[{\"value\":\"ID-0001\"}],"
                + "\"name\":[{\"family\":\"Doe\",\"given\":[\"Jane\"]}]}";
    }

    private static String acceptedTask(String id, String serviceRequestId) {
        return "{\"resourceType\":\"Task\",\"id\":\"" + id + "\",\"status\":\"accepted\",\"intent\":\"order\","
                + "\"basedOn\":[{\"reference\":\"ServiceRequest/" + serviceRequestId + "\"}]}";
    }

    private static String bundleOf(String... resources) {
        return bundleOf(resources, null);
    }

    private static String bundleOf(String[] resources, String next) {
        StringBuilder entries = new StringBuilder();
        for (String resource : resources) {
            if (entries.length() > 0) {
                entries.append(',');
            }
            entries.append("{\"resource\":").append(resource).append('}');
        }
        String link = next == null
                ? ""
                : "\"link\":[{\"relation\":\"self\",\"url\":\"" + FOREIGN_BASE
                        + "/ServiceRequest\"},{\"relation\":\"next\",\"url\":\"" + next + "\"}],";
        return "{\"resourceType\":\"Bundle\",\"type\":\"searchset\"," + link + "\"entry\":[" + entries + "]}";
    }
}
