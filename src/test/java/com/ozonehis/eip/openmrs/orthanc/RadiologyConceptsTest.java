/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The radiology concepts come from configuration only: a uuid list, or the members of a concept
 * set. With neither there are none. The modality comes from the configured mapping, then the
 * order's name, then the fallback modality.
 */
class RadiologyConceptsTest {

    // Made-up concept uuids
    private static final String XRAY = "a1b2c3d4-0001-4000-8000-000000000001";

    private static final String ULTRASOUND = "a1b2c3d4-0002-4000-8000-000000000002";

    private static final String CT = "a1b2c3d4-0003-4000-8000-000000000003";

    private static final String OTHER = "11111111-2222-3333-4444-555555555555";

    private static final String SET = "6a1c3f0e-5d2b-4c8e-9f47-1b2e3d4c5a60";

    private static final String MODALITIES = ULTRASOUND + ":US, " + CT + ":ct";

    private static RadiologyConcepts withModalities(String modalities, String fallback) {
        return new RadiologyConcepts(XRAY, modalities, fallback, null, null, Duration.ofMinutes(10), Clock.systemUTC());
    }

    // ---- The uuid list ----

    @Test
    void nothingIsRadiologyWhenNothingIsConfigured() {
        for (RadiologyConcepts concepts :
                new RadiologyConcepts[] {new RadiologyConcepts(), new RadiologyConcepts(null)}) {
            assertTrue(concepts.getUuids().isEmpty());
            assertFalse(concepts.contains(XRAY));
            assertFalse(concepts.contains(null));
        }
    }

    @Test
    void aBlankListIsAnEmptyList() {
        for (String blank : new String[] {"", "   ", ",", " , ,"}) {
            assertTrue(new RadiologyConcepts(blank).getUuids().isEmpty(), "for '" + blank + "'");
        }
    }

    @Test
    void theConfiguredListIsTheRadiologyConcepts() {
        RadiologyConcepts concepts = new RadiologyConcepts(" " + XRAY + " , " + OTHER + ",");

        assertEquals(setOf(XRAY, OTHER), concepts.getUuids());
        assertTrue(concepts.contains(OTHER));
        assertTrue(concepts.contains(XRAY));
        assertFalse(concepts.contains(ULTRASOUND));
        assertFalse(concepts.contains(null));
        assertFalse(concepts.contains(""));
    }

    @Test
    void aListWithAnythingThatIsNotAUuidIsRejectedAsAWhole() {
        // One typo must not leave a partial list: that would drop the mistyped concept in silence.
        RadiologyConcepts concepts = new RadiologyConcepts(XRAY + ",not-a-uuid," + OTHER);

        assertTrue(concepts.getUuids().isEmpty());
        assertFalse(concepts.contains(XRAY));
    }

    @Test
    void theEnvironmentVariableRadiologyConceptUuidsResolvesTheProperty() {
        // How the value reaches the container: the environment sets RADIOLOGY_CONCEPT_UUIDS, and
        // Spring's environment lookup maps it onto radiology.concept.uuids, which EIPAppConfig reads.
        String resolved = environmentWith("RADIOLOGY_CONCEPT_UUIDS", XRAY)
                .resolvePlaceholders("${" + RadiologyConcepts.PROPERTY + ":}");

        assertEquals(XRAY, resolved);
        assertEquals(Collections.singleton(XRAY), new RadiologyConcepts(resolved).getUuids());
    }

    // ---- The modality ----

    @Test
    void theMappedModalityWinsOverTheName() {
        RadiologyConcepts concepts = withModalities(MODALITIES, null);

        // Names chosen so the name alone would have got each one wrong.
        assertEquals("US", concepts.modalityOf(ULTRASOUND, "Abdominal"));
        assertEquals("US", concepts.modalityOf(ULTRASOUND.toUpperCase(), "CT scan"));
        assertEquals("CT", concepts.modalityOf(CT, "Head"));
        assertEquals("CT", concepts.modalityOf(CT, "Pelvic ultrasound"));
    }

    @Test
    void withoutAMappingTheModalityComesFromTheName() {
        for (RadiologyConcepts concepts :
                new RadiologyConcepts[] {new RadiologyConcepts(XRAY), withModalities(MODALITIES, null)}) {
            assertEquals("CT", concepts.modalityOf(XRAY, "CT Scan Head"));
            assertEquals("US", concepts.modalityOf(XRAY, "Pelvic ultrasound"));
            assertEquals("US", concepts.modalityOf(XRAY, "Echocardiography"));
            assertEquals("MR", concepts.modalityOf(XRAY, "MRI brain"));
        }
    }

    @Test
    void theNameIsReadWithoutCaseOrAccents() {
        RadiologyConcepts concepts = new RadiologyConcepts(XRAY);

        assertEquals("US", concepts.modalityOf(XRAY, "\u00c9CHO abdominal"));
        assertEquals("US", concepts.modalityOf(XRAY, "\u00e9cho pelvic"));
    }

    @Test
    void anOrderOfNoRecognisedModalityGetsDxByDefault() {
        RadiologyConcepts concepts = new RadiologyConcepts(XRAY);

        assertEquals("DX", concepts.getXrayModality());
        assertEquals("DX", concepts.modalityOf(XRAY, "Chest X-ray"));
        assertEquals("DX", concepts.modalityOf(XRAY, null));
        assertEquals("DX", concepts.modalityOf(null, null));
    }

    @Test
    void theFallbackModalityIsConfigurableAndUpperCased() {
        RadiologyConcepts concepts = withModalities(MODALITIES, " cr ");

        assertEquals("CR", concepts.getXrayModality());
        assertEquals("CR", concepts.modalityOf(XRAY, "Chest X-ray"));
        // Mapped and named modalities are not affected by it.
        assertEquals("US", concepts.modalityOf(ULTRASOUND, "Abdominal"));
        assertEquals("CT", concepts.modalityOf(CT, "Head"));
        assertEquals("MR", concepts.modalityOf(OTHER, "MRI brain"));
    }

    @Test
    void aBlankOrInvalidFallbackModalityIsDx() {
        for (String value : new String[] {null, "", "   ", "D-X", "DIGITAL RADIOGRAPHY X", "DX;CR"}) {
            assertEquals("DX", new RadiologyConcepts(null, value).getXrayModality(), "for '" + value + "'");
        }
    }

    @Test
    void anInvalidModalityPairIsLeftOutAndTheOthersAreKept() {
        RadiologyConcepts concepts =
                withModalities("not-a-uuid:US," + ULTRASOUND + ":U-S," + OTHER + "," + CT + ":CT,,", null);

        assertEquals("CT", concepts.modalityOf(CT, "Head"));
        assertEquals("DX", concepts.modalityOf(ULTRASOUND, "Abdominal"));
        assertEquals("DX", concepts.modalityOf(OTHER, "Abdominal"));
    }

    @Test
    void theEnvironmentVariablesResolveTheModalityProperties() {
        assertEquals(
                "CR",
                environmentWith("ORTHANC_WORKLIST_XRAY_MODALITY", "CR")
                        .resolvePlaceholders("${" + RadiologyConcepts.XRAY_MODALITY_PROPERTY + ":}"));
        assertEquals(
                MODALITIES,
                environmentWith("RADIOLOGY_CONCEPT_MODALITIES", MODALITIES)
                        .resolvePlaceholders("${" + RadiologyConcepts.MODALITIES_PROPERTY + ":}"));
    }

    // ---- The concept set ----

    /** A clock the test moves by hand. */
    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-10-07T08:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** A set loader that returns, or throws, whatever the test queued, and counts its calls. */
    private static final class FakeSet implements Function<String, Set<String>> {
        private final List<Object> answers = new ArrayList<>();
        private final List<String> calls = new ArrayList<>();

        FakeSet then(Object answer) {
            answers.add(answer);
            return this;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Set<String> apply(String setUuid) {
            calls.add(setUuid);
            Object answer = answers.size() > 1 ? answers.remove(0) : answers.get(0);
            if (answer instanceof RuntimeException) {
                throw (RuntimeException) answer;
            }
            return (Set<String>) answer;
        }
    }

    private static Set<String> setOf(String... uuids) {
        return new LinkedHashSet<>(Arrays.asList(uuids));
    }

    private final TestClock clock = new TestClock();

    private RadiologyConcepts withSet(String configured, FakeSet set) {
        return new RadiologyConcepts(configured, null, null, SET, set, Duration.ofMinutes(10), clock);
    }

    @Test
    void theConceptSetMembersAreTheRadiologyConcepts() {
        FakeSet set = new FakeSet().then(setOf(ULTRASOUND, OTHER));
        RadiologyConcepts concepts = withSet(XRAY, set);

        assertEquals(setOf(ULTRASOUND, OTHER), concepts.getUuids());
        // A concept added to the set gets a worklist entry without a restart; one left out does not.
        assertTrue(concepts.contains(OTHER));
        assertFalse(concepts.contains(XRAY));
        assertEquals(Collections.singletonList(SET), set.calls);
    }

    @Test
    void theSetIsCachedAndReadAgainWhenTheCacheExpires() {
        FakeSet set = new FakeSet().then(setOf(XRAY)).then(setOf(XRAY, OTHER));
        RadiologyConcepts concepts = withSet(null, set);

        assertEquals(setOf(XRAY), concepts.getUuids());
        clock.advance(Duration.ofMinutes(9));
        concepts.contains(XRAY);
        assertEquals(setOf(XRAY), concepts.getUuids());
        assertEquals(1, set.calls.size(), "read once within the cache period");

        clock.advance(Duration.ofMinutes(2));
        assertEquals(setOf(XRAY, OTHER), concepts.getUuids());
        assertEquals(2, set.calls.size());
    }

    @Test
    void anUnreadableSetFallsBackToTheConfiguredListAndIsRetriedAfterAMinute() {
        FakeSet set = new FakeSet().then(new RuntimeException("HTTP 401")).then(setOf(OTHER));
        RadiologyConcepts concepts = withSet(XRAY, set);

        assertEquals(Collections.singleton(XRAY), concepts.getUuids());
        concepts.getUuids();
        assertEquals(1, set.calls.size(), "not retried on every order");

        clock.advance(RadiologyConcepts.RETRY_AFTER_FAILURE);
        assertEquals(setOf(OTHER), concepts.getUuids());
    }

    @Test
    void anUnreadableSetWithNoConfiguredListLeavesNoRadiologyConcepts() {
        RadiologyConcepts concepts = withSet(null, new FakeSet().then(new RuntimeException("connection refused")));

        assertTrue(concepts.getUuids().isEmpty());
    }

    @Test
    void aFailedReReadKeepsTheMembersReadBefore() {
        FakeSet set = new FakeSet().then(setOf(OTHER)).then(new RuntimeException("timeout"));
        RadiologyConcepts concepts = withSet(XRAY, set);

        assertEquals(setOf(OTHER), concepts.getUuids());
        clock.advance(Duration.ofMinutes(11));
        assertEquals(setOf(OTHER), concepts.getUuids());
        assertEquals(2, set.calls.size());
    }

    @Test
    void anEmptySetFallsBackToTheConfiguredList() {
        RadiologyConcepts concepts = withSet(XRAY, new FakeSet().then(Collections.<String>emptySet()));

        assertEquals(Collections.singleton(XRAY), concepts.getUuids());
    }

    @Test
    void aSetUuidThatIsNotAUuidIsIgnored() {
        FakeSet set = new FakeSet().then(setOf(OTHER));
        RadiologyConcepts concepts =
                new RadiologyConcepts(XRAY, null, null, "Imaging procedures", set, Duration.ofMinutes(10), clock);

        assertEquals(Collections.singleton(XRAY), concepts.getUuids());
        assertTrue(set.calls.isEmpty());
    }

    @Test
    void theEnvironmentVariableRadiologyConceptSetUuidResolvesTheSetProperty() {
        assertEquals(
                SET,
                environmentWith("RADIOLOGY_CONCEPT_SET_UUID", SET)
                        .resolvePlaceholders("${" + RadiologyConcepts.SET_PROPERTY + ":}"));
    }

    private static StandardEnvironment environmentWith(String variable, String value) {
        StandardEnvironment environment = new StandardEnvironment();
        environment
                .getPropertySources()
                .replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Collections.<String, Object>singletonMap(variable, value)));
        return environment;
    }
}
