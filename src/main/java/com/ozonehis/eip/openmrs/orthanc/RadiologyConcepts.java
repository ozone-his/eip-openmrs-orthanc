/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * Which order concepts get a modality worklist entry, and which DICOM modality each one is.
 *
 * <p>Nothing is built in: the list comes from configuration only.
 *
 * <ul>
 *   <li>{@value #SET_PROPERTY} (environment variable {@code RADIOLOGY_CONCEPT_SET_UUID}) names an
 *       OpenMRS concept set. Its members, read from OpenMRS as FHIR {@code ValueSet/{uuid}} and
 *       cached for {@value #CACHE_SECONDS_PROPERTY} seconds (default {@value
 *       #DEFAULT_CACHE_SECONDS}), are the radiology concepts. A concept added to the set is picked
 *       up without a restart. Members that are themselves sets are not followed.
 *   <li>{@value #PROPERTY} (environment variable {@code RADIOLOGY_CONCEPT_UUIDS}) is a
 *       comma-separated list of concept uuids. It is used when no set is configured, until the set
 *       has been read once, and whenever the set cannot be read or comes back empty. A failed read
 *       of the set keeps the last good members and is retried after {@link #RETRY_AFTER_FAILURE}.
 * </ul>
 *
 * <p>With neither, the list is empty: no order is a radiology order and no worklist entry is
 * created. A {@value #PROPERTY} value that contains anything that is not a uuid is rejected as a
 * whole, with a WARN, and the list is empty; it never becomes a partial list, which would drop the
 * mistyped concept in silence.
 *
 * <p>The modality of an order is, in this order: the one mapped to its concept in {@value
 * #MODALITIES_PROPERTY} (environment variable {@code RADIOLOGY_CONCEPT_MODALITIES}, {@code
 * uuid:MODALITY} pairs separated by commas); CT, US or MR when the order's name says so; otherwise
 * the fallback modality {@value #XRAY_MODALITY_PROPERTY} (environment variable {@code
 * ORTHANC_WORKLIST_XRAY_MODALITY}, default {@value #DEFAULT_XRAY_MODALITY}). See {@link
 * #modalityOf}.
 */
@Slf4j
public class RadiologyConcepts {

    /** Property the list is read from. Spring maps the environment variable RADIOLOGY_CONCEPT_UUIDS onto it. */
    public static final String PROPERTY = "radiology.concept.uuids";

    /** Concept set whose members are the radiology concepts. Environment variable RADIOLOGY_CONCEPT_SET_UUID. */
    public static final String SET_PROPERTY = "radiology.concept.set.uuid";

    /** How long the set's members are cached. Environment variable RADIOLOGY_CONCEPT_SET_CACHE_SECONDS. */
    public static final String CACHE_SECONDS_PROPERTY = "radiology.concept.set.cache.seconds";

    public static final long DEFAULT_CACHE_SECONDS = 600;

    /** The modality of individual concepts. Environment variable RADIOLOGY_CONCEPT_MODALITIES. */
    public static final String MODALITIES_PROPERTY = "radiology.concept.modalities";

    /** After a failed read of the set, wait this long before asking OpenMRS again. */
    static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(1);

    /**
     * Property the modality of an order that is neither mapped nor recognised by name is read from.
     * Spring maps the environment variable ORTHANC_WORKLIST_XRAY_MODALITY onto it.
     */
    public static final String XRAY_MODALITY_PROPERTY = "orthanc.worklist.xray.modality";

    /**
     * DX, digital radiography. XR is not a DICOM defined term for Modality (0008,0060); a modality
     * that filters its worklist query on its own modality would never match an entry labelled XR.
     */
    public static final String DEFAULT_XRAY_MODALITY = "DX";

    /** A DICOM Code String: at most 16 upper-case letters, digits, underscores or spaces. */
    private static final Pattern CODE_STRING = Pattern.compile("^[A-Z0-9_ ]{1,16}$");

    private static final Pattern UUID =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private static final Pattern DIACRITICS = Pattern.compile("\\p{M}+");

    private final Set<String> uuids;

    private final Map<String, String> modalityByConcept;

    private final String xrayModality;

    private final String conceptSetUuid;

    private final Function<String, Set<String>> setMembersLoader;

    private final Duration cacheTtl;

    private final Clock clock;

    private volatile Set<String> setMembers;

    private volatile Instant nextSetRead = Instant.MIN;

    /** No radiology concepts: no worklist entry is ever created. */
    public RadiologyConcepts() {
        this(null);
    }

    /**
     * @param configured the raw {@value #PROPERTY} value; null or blank means "no concepts"
     */
    public RadiologyConcepts(String configured) {
        this(configured, null);
    }

    /**
     * @param configured the raw {@value #PROPERTY} value; null or blank means "no concepts"
     * @param xrayModality the raw {@value #XRAY_MODALITY_PROPERTY} value; null or blank means
     *     {@value #DEFAULT_XRAY_MODALITY}
     */
    public RadiologyConcepts(String configured, String xrayModality) {
        this(configured, null, xrayModality, null, null, Duration.ofSeconds(DEFAULT_CACHE_SECONDS), Clock.systemUTC());
    }

    /**
     * @param configured the raw {@value #PROPERTY} value; null or blank means "no concepts"
     * @param modalities the raw {@value #MODALITIES_PROPERTY} value; null or blank means "none mapped"
     * @param xrayModality the raw {@value #XRAY_MODALITY_PROPERTY} value; null or blank means
     *     {@value #DEFAULT_XRAY_MODALITY}
     * @param conceptSetUuid the raw {@value #SET_PROPERTY} value; null or blank means "no set"
     * @param setMembersLoader reads the members of a concept set, e.g. {@link FhirConceptSetMembers}
     * @param cacheTtl how long a successful read of the set is used before it is read again
     */
    public RadiologyConcepts(
            String configured,
            String modalities,
            String xrayModality,
            String conceptSetUuid,
            Function<String, Set<String>> setMembersLoader,
            Duration cacheTtl,
            Clock clock) {
        this.uuids = resolve(configured);
        this.modalityByConcept = resolveModalities(modalities);
        this.xrayModality = resolveXrayModality(xrayModality);
        this.conceptSetUuid = resolveSet(conceptSetUuid, setMembersLoader, uuids.size());
        this.setMembersLoader = setMembersLoader;
        this.cacheTtl = cacheTtl;
        this.clock = clock;
        if (this.uuids.isEmpty() && this.conceptSetUuid == null) {
            log.info(
                    "Neither {} nor {} is set - no order is a radiology order, no worklist entry will be created",
                    SET_PROPERTY,
                    PROPERTY);
        }
    }

    /** The modality an order is scheduled with when neither the mapping nor its name gives one. */
    public String getXrayModality() {
        return xrayModality;
    }

    /**
     * The radiology concept uuids: the concept set's members when one is configured and readable,
     * otherwise the configured list. Empty when nothing is configured.
     */
    public Set<String> getUuids() {
        if (conceptSetUuid == null) {
            return uuids;
        }
        if (!clock.instant().isBefore(nextSetRead)) {
            readSet();
        }
        Set<String> members = setMembers;
        return members != null ? members : uuids;
    }

    /** Whether an order coded with this concept uuid is a radiology order. */
    public boolean contains(String conceptUuid) {
        return conceptUuid != null && getUuids().contains(conceptUuid);
    }

    private synchronized void readSet() {
        Instant now = clock.instant();
        if (now.isBefore(nextSetRead)) {
            return; // another thread read it while this one waited
        }
        try {
            Set<String> loaded = setMembersLoader.apply(conceptSetUuid);
            if (loaded == null || loaded.isEmpty()) {
                throw new IllegalStateException("it has no members");
            }
            if (!loaded.equals(setMembers)) {
                log.info(
                        "{} {} - using its {} members as the radiology concepts: {}",
                        SET_PROPERTY,
                        conceptSetUuid,
                        loaded.size(),
                        loaded);
            }
            setMembers = Collections.unmodifiableSet(new LinkedHashSet<>(loaded));
            nextSetRead = now.plus(cacheTtl);
        } catch (RuntimeException e) {
            nextSetRead = now.plus(RETRY_AFTER_FAILURE);
            Set<String> members = setMembers;
            if (members == null) {
                log.warn(
                        "Could not read the radiology concept set {} ({}) - using the {} configured radiology concepts until it can be read",
                        conceptSetUuid,
                        e.getMessage(),
                        uuids.size());
            } else {
                log.warn(
                        "Could not re-read the radiology concept set {} ({}) - keeping its {} members read before",
                        conceptSetUuid,
                        e.getMessage(),
                        members.size());
            }
        }
    }

    private static String resolveSet(String conceptSetUuid, Function<String, Set<String>> loader, int fallbackSize) {
        if (conceptSetUuid == null || conceptSetUuid.trim().isEmpty()) {
            return null;
        }
        String uuid = conceptSetUuid.trim();
        if (!UUID.matcher(uuid).matches() || loader == null) {
            log.warn(
                    "{} is invalid ('{}') - IGNORING it and using the list of {} radiology concepts",
                    SET_PROPERTY,
                    conceptSetUuid,
                    fallbackSize);
            return null;
        }
        log.info("{} set - the radiology concepts are the members of concept set {}", SET_PROPERTY, uuid);
        return uuid;
    }

    /**
     * The DICOM modality to put on the worklist entry of an order coded with this concept.
     *
     * <p>A concept mapped in {@value #MODALITIES_PROPERTY} gets its modality whatever the order is
     * called. Without a mapping the name is used: it ignores case and accents and recognises CT,
     * ultrasound and MRI. Anything else gets the {@link #getXrayModality() fallback modality}.
     */
    public String modalityOf(String conceptUuid, String procedureName) {
        String mapped = conceptUuid == null ? null : modalityByConcept.get(conceptUuid.toLowerCase(Locale.ROOT));
        if (mapped != null) {
            return mapped;
        }
        String guessed = modalityFromName(procedureName);
        log.debug("No modality mapped for concept {} - '{}' from the name", conceptUuid, guessed);
        return guessed != null ? guessed : xrayModality;
    }

    /** CT, US or MR when the name says so, otherwise null. Ignores case and accents. */
    static String modalityFromName(String procedureName) {
        if (procedureName == null) {
            return null;
        }
        String desc = DIACRITICS
                .matcher(Normalizer.normalize(procedureName, Normalizer.Form.NFD))
                .replaceAll("")
                .toLowerCase(Locale.ROOT);
        if (desc.contains("ct") || desc.contains("scan")) return "CT";
        if (desc.contains("ultrasound") || desc.contains("echo")) return "US";
        if (desc.contains("mri") || desc.contains("mr ")) return "MR";
        return null;
    }

    /**
     * The {@code uuid:MODALITY} pairs of {@value #MODALITIES_PROPERTY}. A pair that is not a uuid
     * and a DICOM Code String is left out with a WARN; the others are kept, because a concept
     * without a mapping still gets a modality from its name.
     */
    private static Map<String, String> resolveModalities(String configured) {
        Map<String, String> modalities = new LinkedHashMap<>();
        if (configured == null || configured.trim().isEmpty()) {
            return modalities;
        }
        for (String entry : configured.split(",")) {
            String pair = entry.trim();
            if (pair.isEmpty()) {
                continue;
            }
            int colon = pair.indexOf(':');
            String uuid = colon < 0 ? "" : pair.substring(0, colon).trim();
            String modality = colon < 0 ? "" : pair.substring(colon + 1).trim().toUpperCase(Locale.ROOT);
            if (!UUID.matcher(uuid).matches() || !CODE_STRING.matcher(modality).matches()) {
                log.warn("{}: IGNORING '{}', expected <concept uuid>:<DICOM modality>", MODALITIES_PROPERTY, pair);
                continue;
            }
            modalities.put(uuid.toLowerCase(Locale.ROOT), modality);
        }
        log.info("{} set - {} concepts have a mapped modality", MODALITIES_PROPERTY, modalities.size());
        return Collections.unmodifiableMap(modalities);
    }

    /**
     * The configured fallback modality, upper-cased, or the default if it is unset or not a DICOM Code
     * String. A bad value is rejected with a WARN rather than written to the worklist: Orthanc would
     * accept it, and the entry would then match no modality's query, in silence.
     */
    private static String resolveXrayModality(String configured) {
        if (configured == null || configured.trim().isEmpty()) {
            log.info(
                    "{} not set - orders of no recognised modality are scheduled as {}",
                    XRAY_MODALITY_PROPERTY,
                    DEFAULT_XRAY_MODALITY);
            return DEFAULT_XRAY_MODALITY;
        }
        String modality = configured.trim().toUpperCase(Locale.ROOT);
        if (!CODE_STRING.matcher(modality).matches()) {
            log.warn(
                    "{} is not a DICOM modality code ('{}') - IGNORING it, orders of no recognised modality are scheduled as {}",
                    XRAY_MODALITY_PROPERTY,
                    configured,
                    DEFAULT_XRAY_MODALITY);
            return DEFAULT_XRAY_MODALITY;
        }
        log.info("{} set - orders of no recognised modality are scheduled as {}", XRAY_MODALITY_PROPERTY, modality);
        return modality;
    }

    private static Set<String> resolve(String configured) {
        if (configured == null || configured.trim().isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> parsed = new LinkedHashSet<>();
        List<String> invalid = new ArrayList<>();
        for (String entry : configured.split(",")) {
            String uuid = entry.trim();
            if (uuid.isEmpty()) {
                continue;
            }
            if (UUID.matcher(uuid).matches()) {
                parsed.add(uuid);
            } else {
                invalid.add(uuid);
            }
        }
        if (!invalid.isEmpty()) {
            log.warn(
                    "{} is invalid (not uuids: {}) - IGNORING the whole value, no radiology concept is configured by it. Value was '{}'",
                    PROPERTY,
                    invalid,
                    configured);
            return Collections.emptySet();
        }
        log.info("{} set - using {} configured radiology concepts: {}", PROPERTY, parsed.size(), parsed);
        return Collections.unmodifiableSet(parsed);
    }
}
