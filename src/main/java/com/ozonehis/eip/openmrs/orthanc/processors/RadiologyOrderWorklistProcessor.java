/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ozonehis.eip.openmrs.orthanc.RadiologyConcepts;
import com.ozonehis.eip.openmrs.orthanc.handlers.orthanc.OrthancWorklistHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.orthanc.WorklistFields;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class RadiologyOrderWorklistProcessor implements Processor {

    @Autowired
    private OrthancWorklistHandler orthancWorklistHandler;

    @Value("${openmrs.baseUrl:http://openmrs:8080/openmrs}")
    private String openmrsBaseUrl;

    @Value("${openmrs.username:admin}")
    private String openmrsUsername;

    @Value("${openmrs.password:Admin123}")
    private String openmrsPassword;

    /** The concepts that get a worklist entry; configuration only, see {@link RadiologyConcepts}. */
    @Autowired
    private RadiologyConcepts radiologyConcepts;

    /** Spring maps the environment variable ORTHANC_WORKLIST_PAYMENT_GATE_ENABLED onto this property. */
    public static final String PAYMENT_GATE_PROPERTY = "orthanc.worklist.payment.gate.enabled";

    /**
     * Whether an order waits for its payment before it gets a worklist entry. Off by default: every
     * active radiology order gets an entry as soon as the poll sees it.
     *
     * <p>When on, an entry is created only once OpenMRS holds a FHIR Task with status {@code
     * accepted} whose {@code basedOn} is the order's ServiceRequest. Something else has to write
     * that Task when the order is paid, for instance a billing integration; this bridge only reads
     * it.
     */
    @Value("${" + PAYMENT_GATE_PROPERTY + ":false}")
    private boolean paymentGateEnabled;

    /** Read timeout of every call to OpenMRS; OkHttp's default is 10 s. */
    static final long DEFAULT_READ_TIMEOUT_SECONDS = 120;

    private OkHttpClient httpClient = new OkHttpClient.Builder()
            .readTimeout(DEFAULT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * How far back each poll looks. A window, deliberately, rather than "since the last poll".
     *
     * <p>With the payment gate on, an order waits here until its payment Task appears, and payment
     * can arrive hours or days after the order is written. A since-last-poll cursor would show each
     * order exactly once, in the seconds after it was created and long before anyone has paid, and
     * never look at it again. The window keeps re-examining recent orders, and {@code
     * processedRadiologyOrderRepository} stops the finished ones being redone.
     *
     * <p>Raising it costs larger searches on every poll; lowering it risks stranding an order that
     * is paid late.
     */
    private static final int LOOKBACK_DAYS = 7;

    /**
     * Concept uuids per ServiceRequest search, to keep each URL short. 20 uuids is about 800
     * characters.
     */
    static final int CODES_PER_SEARCH = 20;

    /** ServiceRequests asked for per FHIR page. */
    static final int PAGE_SIZE = 100;

    /**
     * Ceiling on the pages one poll will follow - 5,000 ServiceRequests at {@link #PAGE_SIZE}.
     *
     * <p>Only a guard. It exists so that a server that keeps answering with a {@code next} link - a
     * paging bug, a cache that hands back the same page - costs one WARN and a bounded poll rather
     * than a thread that never comes back, since the next poll is scheduled only after this one
     * returns.
     */
    static final int MAX_PAGES = 50;

    @Autowired
    private com.ozonehis.eip.openmrs.orthanc.repository.ProcessedRadiologyOrderRepository
            processedRadiologyOrderRepository;

    @Override
    public void process(Exchange exchange) throws Exception {
        String since = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now().minus(LOOKBACK_DAYS, ChronoUnit.DAYS));

        log.debug("Polling for radiology ServiceRequests since {}", since);

        try {
            // Bounded by _lastUpdated, not by _sort: the OpenMRS FHIR2 module does not honour
            // _sort and returns the oldest records first, so a sorted first page never held a new
            // order. _lastUpdated=gt is honoured.
            //
            // Every page is read, not just the first: the oldest-first order still applies inside
            // the window, so a new order can sit on a later page.
            //
            // Only imaging orders are asked for, by code. FHIR2 honours `code` together with
            // _lastUpdated; `status` and `category` are rejected with HTTP 400, hence the status
            // check below. The concept check below stays too, so a filter FHIR2 silently dropped
            // costs time, not correctness.
            List<JsonNode> entries = searchRadiologyOrders(since);

            log.debug("Found {} ServiceRequests updated since {}", entries.size(), since);
            int count = 0;
            for (JsonNode entry : entries) {
                JsonNode sr = entry.path("resource");
                String srId = sr.path("id").asText("");
                String authored = sr.path("authoredOn").asText("");

                log.debug(
                        "Checking SR id={} status={} code_codings_size={} coding_isArray={}",
                        srId,
                        sr.path("status").asText(),
                        sr.path("code").path("coding").size(),
                        sr.path("code").path("coding").isArray());
                if (processedRadiologyOrderRepository.exists(srId)) {
                    log.debug("Already processed {}", srId);
                    continue;
                }

                // Only process active orders
                String status = sr.path("status").asText("");
                if (!"active".equals(status)) {
                    log.debug("Skipping non-active SR {} status={}", srId, status);
                    continue;
                }

                // Filter by concept UUID whitelist, keeping the matched concept for the modality
                String radiologyConcept = null;
                for (JsonNode coding : sr.path("code").path("coding")) {
                    String conceptCode = coding.path("code").asText("");
                    log.debug("SR {} concept code: {}", srId.substring(0, 8), conceptCode);
                    if (radiologyConcepts.contains(conceptCode)) {
                        radiologyConcept = conceptCode;
                        break;
                    }
                }
                if (radiologyConcept == null) {
                    log.info("Skipping non-radiology SR {}", srId.substring(0, 8));
                    continue;
                }
                // Get patient info
                String patientRef = sr.path("subject").path("reference").asText("");
                String patientUuid = patientRef.contains("/") ? patientRef.split("/")[1] : patientRef;
                JsonNode patient = fetchFhir(openmrsBaseUrl + "/ws/fhir2/R4/Patient/" + patientUuid);
                if (patient == null) continue;

                // Patient identifier
                String patientId = patientUuid;
                for (JsonNode id : patient.path("identifier")) {
                    String val = id.path("value").asText("");
                    if (!val.isEmpty() && !val.equals(patientUuid)) {
                        patientId = val;
                        break;
                    }
                }

                // Patient name
                String family = patient.path("name").path(0).path("family").asText("");
                String given =
                        patient.path("name").path(0).path("given").path(0).asText("");
                String dicomName = family + "^" + given;

                // Procedure
                String procedureDesc = sr.path("code").path("text").asText("Radiology");
                String accessionNumber = srId.replace("-", "").substring(0, 12).toUpperCase();

                // Modality mapped to the concept, else from the name, else the fallback modality
                String modality = radiologyConcepts.modalityOf(radiologyConcept, procedureDesc);

                // Optional payment gate: wait for an accepted Task based on this order. A missing
                // Task means payment is not confirmed yet; a Task in any other status (for example
                // entered-in-error) is never a green light. Both cases skip the order for now.
                if (paymentGateEnabled && !isPaymentConfirmedViaTask(srId)) {
                    log.debug(
                            "No payment Task found for ServiceRequest {} (patient {}, procedure '{}'), skipping worklist",
                            srId,
                            patientUuid,
                            procedureDesc);
                    continue;
                }

                // Birth date, sex and prescriber: optional, so a value that is missing
                // or unreadable is left out of the entry and never blocks it.
                String birthDate =
                        WorklistFields.birthDate(patient.path("birthDate").asText(null));
                String sex = WorklistFields.sex(patient.path("gender").asText(null));
                String referringPhysician = referringPhysicianOf(sr);

                try {
                    orthancWorklistHandler.createWorklistEntry(
                            patientId,
                            dicomName,
                            accessionNumber,
                            procedureDesc,
                            modality,
                            birthDate,
                            sex,
                            referringPhysician);
                    processedRadiologyOrderRepository.save(srId, accessionNumber);
                    count++;
                } catch (Exception e) {
                    log.error("Failed to create worklist for order {}: {}", srId, e.getMessage());
                }
            }

            if (count > 0) {
                log.info("Created {} Orthanc worklist entries from radiology orders", count);
            }
        } catch (OrderSearchException e) {
            // One line, no stack trace, and not "no orders": the poll is retried on its schedule.
            log.warn("Radiology order search failed, no order examined this poll: {}", e.getMessage());
        } catch (Exception e) {
            log.error("Error polling radiology orders: {}", e.getMessage());
        }
    }

    /**
     * The order's prescriber as a DICOM PN, or null. The ServiceRequest's {@code requester} points
     * at a Practitioner, whose structured name gives {@code Family^Given}; when the Practitioner
     * cannot be read or has no name, the requester's {@code display} is used as the family
     * component, and without either the tag is omitted. A failure is one WARN, never an error.
     */
    String referringPhysicianOf(JsonNode serviceRequest) {
        JsonNode requester = serviceRequest.path("requester");
        String reference = requester.path("reference").asText("");
        if (reference.startsWith("Practitioner/") && reference.length() > "Practitioner/".length()) {
            JsonNode practitioner = fetchFhir(openmrsBaseUrl + "/ws/fhir2/R4/" + reference);
            if (practitioner == null) {
                log.warn(
                        "Could not read {} for the referring physician of ServiceRequest {}, "
                                + "using the requester's display name if any",
                        reference,
                        serviceRequest.path("id").asText(""));
            } else {
                String name = WorklistFields.personName(
                        practitioner.path("name").path(0).path("family").asText(""),
                        practitioner.path("name").path(0).path("given").path(0).asText(""));
                if (name != null) {
                    return name;
                }
            }
        }
        return WorklistFields.personName(requester.path("display").asText(""), "");
    }

    /** A ServiceRequest search that could not be read to its end; its message names the cause. */
    static class OrderSearchException extends RuntimeException {
        OrderSearchException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The imaging ServiceRequests changed since {@code since}: one search per {@link
     * #CODES_PER_SEARCH} concept uuids, each read to its last page, without duplicates (an order
     * whose concept appears in two searches' lists is impossible, but a page boundary moving between
     * two reads can repeat an entry).
     *
     * @throws OrderSearchException when any page of any search cannot be read: a partial answer
     *     would hide the orders on the page that failed, and an empty one would read as "no orders".
     */
    List<JsonNode> searchRadiologyOrders(String since) {
        List<String> uuids = new ArrayList<>(radiologyConcepts.getUuids());
        Map<String, JsonNode> found = new LinkedHashMap<>();
        for (int from = 0; from < uuids.size(); from += CODES_PER_SEARCH) {
            String codes = String.join(",", uuids.subList(from, Math.min(from + CODES_PER_SEARCH, uuids.size())));
            String url = openmrsBaseUrl + "/ws/fhir2/R4/ServiceRequest" + "?code=" + codes + "&_lastUpdated=gt" + since
                    + "&_count=" + PAGE_SIZE;
            for (JsonNode entry : fetchAllPages(url)) {
                String id = entry.path("resource").path("id").asText("");
                found.putIfAbsent(id.isEmpty() ? "#" + found.size() : id, entry);
            }
        }
        return new ArrayList<>(found.values());
    }

    /**
     * Every entry of a FHIR search, following the bundle's {@code link[relation=next]} to the end.
     *
     * <p>A page that cannot be read - first or later - throws {@link OrderSearchException}: a failed
     * search is not an empty answer. A next link that repeats one already read, or
     * more than {@link #MAX_PAGES} pages, stop the walk with a WARN and keep what was read: those
     * are guards against a looping server, not failures.
     *
     * <p>Each next link is rebased onto {@code openmrsBaseUrl} by {@link #rebaseOnOpenmrs}.
     */
    List<JsonNode> fetchAllPages(String firstPageUrl) {
        JsonNode bundle = fetchPage(firstPageUrl);
        List<JsonNode> entries = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        visited.add(firstPageUrl);
        int pages = 1;
        while (true) {
            for (JsonNode entry : bundle.path("entry")) {
                entries.add(entry);
            }
            String next = nextLink(bundle);
            if (next == null) {
                break;
            }
            String nextUrl = rebaseOnOpenmrs(next);
            if (!visited.add(nextUrl)) {
                log.warn(
                        "FHIR next link {} repeats a page already read - stopping after {} pages, {} entries",
                        nextUrl,
                        pages,
                        entries.size());
                break;
            }
            if (pages >= MAX_PAGES) {
                log.warn(
                        "Stopped after {} FHIR pages ({} entries) with more still to read - "
                                + "orders on the unread pages wait for a later poll",
                        pages,
                        entries.size());
                break;
            }
            bundle = fetchPage(nextUrl);
            pages++;
        }
        if (pages > 1) {
            log.debug("Read {} ServiceRequests over {} FHIR pages", entries.size(), pages);
        }
        return entries;
    }

    private static String nextLink(JsonNode bundle) {
        for (JsonNode link : bundle.path("link")) {
            if ("next".equals(link.path("relation").asText(""))) {
                String url = link.path("url").asText("");
                return url.isEmpty() ? null : url;
            }
        }
        return null;
    }

    /**
     * The next-page link, pointed at {@code openmrsBaseUrl} whatever host the server wrote into it.
     *
     * <p>HAPI builds the link from the server base it believes it has, not from the address this
     * bridge used. With {@code fhir2.uriPrefix} unset that is the request's own host, which is
     * correct only by coincidence: set the prefix to a public https address, or put OpenMRS behind a
     * proxy that rewrites the Host header, and the link leads out of the internal network, through
     * the gateway and its login redirect, and the second page fails. Only the path from {@code
     * /ws/fhir2/R4} on, with its {@code ?_getpages=...} query, is kept; a relative link is resolved
     * the same way.
     */
    String rebaseOnOpenmrs(String nextUrl) {
        String fhirPath = "/ws/fhir2/R4";
        int at = nextUrl.indexOf(fhirPath);
        if (at >= 0) {
            return openmrsBaseUrl + nextUrl.substring(at);
        }
        if (nextUrl.startsWith("?")) {
            return openmrsBaseUrl + fhirPath + nextUrl;
        }
        return nextUrl;
    }

    /**
     * True only if THIS ServiceRequest has an accepted payment Task.
     *
     * <p>The search uses the typed form {@code ?based-on=ServiceRequest/<uuid>}. The OpenMRS FHIR2
     * module silently ignores the bare-uuid form {@code ?based-on=<uuid>} and returns every Task in
     * the system; the typed form is honoured and returns only the matching Task.
     *
     * <p>The basedOn link is still checked here, in Java, and not left to the server: if the
     * search parameter is ignored, trusting the server to filter means that a single accepted Task,
     * anywhere, for any patient, authorises every radiology order.
     */
    private boolean isPaymentConfirmedViaTask(String serviceRequestId) {
        JsonNode bundle = fetchFhir(openmrsBaseUrl + "/ws/fhir2/R4/Task?based-on=ServiceRequest/" + serviceRequestId);
        if (bundle == null) {
            return false;
        }
        for (JsonNode entry : bundle.path("entry")) {
            JsonNode task = entry.path("resource");
            if (!"accepted".equals(task.path("status").asText(""))) {
                continue;
            }
            if (referencesServiceRequest(task, serviceRequestId)) {
                return true;
            }
            log.debug(
                    "Ignoring accepted Task {} - it is not based on ServiceRequest {}",
                    task.path("id").asText(""),
                    serviceRequestId);
        }
        return false;
    }

    /**
     * Whether a Task's basedOn actually points at the given ServiceRequest.
     *
     * <p>basedOn is 0..* in FHIR, so it is normally an array, but a server is free to emit a single
     * object - both shapes are handled rather than assumed. References are compared on the trailing
     * id so that "ServiceRequest/<uuid>", a bare "<uuid>" and an absolute URL all match.
     */
    private boolean referencesServiceRequest(JsonNode task, String serviceRequestId) {
        JsonNode basedOn = task.path("basedOn");
        for (JsonNode ref : basedOn.isArray() ? basedOn : java.util.Collections.singletonList(basedOn)) {
            String reference = ref.path("reference").asText("");
            if (reference.isEmpty()) {
                continue;
            }
            String id = reference.substring(reference.lastIndexOf('/') + 1);
            if (serviceRequestId.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * One page of a search. The next links point at the server's own host; {@link #rebaseOnOpenmrs}
     * has already put them on {@code openmrsBaseUrl}, and the same Basic authentication is sent as
     * for the first request.
     */
    private JsonNode fetchPage(String url) {
        try {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Authorization", basicAuthorization())
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    throw new java.io.IOException("HTTP " + response.code());
                }
                return mapper.readTree(response.body().string());
            }
        } catch (Exception e) {
            // The URL carries no credentials, only concept uuids and a date.
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            throw new OrderSearchException(
                    root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage()), e);
        }
    }

    private String basicAuthorization() {
        return "Basic " + Base64.getEncoder().encodeToString((openmrsUsername + ":" + openmrsPassword).getBytes());
    }

    /** Applies the configured read timeout; {@value #DEFAULT_READ_TIMEOUT_SECONDS} s unless set. */
    @Value("${openmrs.fhir.read.timeout.seconds:" + DEFAULT_READ_TIMEOUT_SECONDS + "}")
    void setReadTimeoutSeconds(long seconds) {
        httpClient =
                httpClient.newBuilder().readTimeout(seconds, TimeUnit.SECONDS).build();
    }

    private JsonNode fetchFhir(String url) {
        try {
            Request request = new Request.Builder()
                    .url(url)
                    .header("Authorization", basicAuthorization())
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) return null;
                return mapper.readTree(response.body().string());
            }
        } catch (Exception e) {
            log.warn("Failed to fetch {}: {}", url, e.getMessage());
            return null;
        }
    }
}
