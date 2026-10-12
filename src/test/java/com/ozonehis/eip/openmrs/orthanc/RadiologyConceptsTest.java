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

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The radiology concept list is configurable and never silently empty (UVL-EMR#253), and the
 * modality comes from the concept (UVL-EMR#304).
 */
class RadiologyConceptsTest {

    private static final String RX01 = "e3dea2c8-62c6-4487-bdaa-1d009642f7ad";

    private static final String RX02 = "82e7d36c-078d-40c6-9854-92b376099307";

    private static final String RX07 = "0a5ba175-fb7e-4d66-aa6a-ba058f3468c1";

    private static final String EC01 = "8155e2e0-5b62-42bc-b47c-0702aaafe3df";

    private static final String EC02 = "521361cf-ce7d-49a6-9721-8ebad1b76702";

    private static final String OTHER = "11111111-2222-3333-4444-555555555555";

    /** The list both bridges hard-coded before #253. */
    private static final Set<String> HARD_CODED_BEFORE_253 = new LinkedHashSet<>(Arrays.asList(
            "e3dea2c8-62c6-4487-bdaa-1d009642f7ad",
            "82e7d36c-078d-40c6-9854-92b376099307",
            "701257a2-885e-4249-8319-d9597d2970af",
            "b25dcc00-800f-48ac-b31a-f1e9cc53d787",
            "81e0643c-a871-475e-8bd5-93945da8877d",
            "1a5e3d73-f897-47ed-840b-d4537b7cc586",
            "0a5ba175-fb7e-4d66-aa6a-ba058f3468c1",
            "d0b5d4a0-1001-0000-0000-000000000001",
            "d0b5d4a0-1002-0000-0000-000000000001",
            "d0b5d4a0-1003-0000-0000-000000000001",
            "d0b5d4a0-1004-0000-0000-000000000001",
            "d0b5d4a0-1005-0000-0000-000000000001",
            "d0b5d4a0-1006-0000-0000-000000000001",
            "d0b5d4a0-1007-0000-0000-000000000001",
            "d0b5d4a0-1008-0000-0000-000000000001"));

    /** The default since #304: the list before #253 plus the EC01/EC02 ultrasound concepts. */
    private static final Set<String> DEFAULT_SINCE_304 = new LinkedHashSet<>(HARD_CODED_BEFORE_253);

    static {
        DEFAULT_SINCE_304.add(EC01);
        DEFAULT_SINCE_304.add(EC02);
    }

    @Test
    void defaultIsTheFifteenConceptsHardCodedBeforePlusTheTwoUltrasounds() {
        assertEquals(17, RadiologyConcepts.DEFAULT_UUIDS.size());
        assertEquals(DEFAULT_SINCE_304, RadiologyConcepts.DEFAULT_UUIDS);
        assertEquals(DEFAULT_SINCE_304, new RadiologyConcepts().getUuids());
        assertEquals(DEFAULT_SINCE_304, new RadiologyConcepts(null).getUuids());
    }

    @Test
    void ultrasoundConceptsAreRadiologyByDefault() {
        RadiologyConcepts concepts = new RadiologyConcepts();

        assertTrue(concepts.contains(EC01));
        assertTrue(concepts.contains(EC02));
    }

    @Test
    void everyDefaultConceptHasAModality() {
        assertEquals(RadiologyConcepts.DEFAULT_UUIDS, RadiologyConcepts.MODALITY_BY_CONCEPT.keySet());
    }

    @Test
    void modalityComesFromTheConceptNotTheName() {
        // Names chosen so the old heuristic would have got each one wrong.
        assertEquals("US", RadiologyConcepts.modalityFor(EC01, "EC01 - Abdominal"));
        assertEquals("US", RadiologyConcepts.modalityFor(EC02, "Gastrointestinal"));
        assertEquals("CT", RadiologyConcepts.modalityFor(RX07, "RX07 - Head"));
        assertEquals("XR", RadiologyConcepts.modalityFor(RX01, "RX01 - Chest X-ray"));
        assertEquals("XR", RadiologyConcepts.modalityFor(RX01, "Chest scan"));
        assertEquals("XR", RadiologyConcepts.modalityFor("d0b5d4a0-1006-0000-0000-000000000001", "Spine"));
    }

    @Test
    void anUnmappedConfiguredConceptFallsBackToTheNameHeuristic() {
        assertEquals("CT", RadiologyConcepts.modalityFor(OTHER, "CT Scan Head"));
        assertEquals("US", RadiologyConcepts.modalityFor(OTHER, "Pelvic ultrasound"));
        assertEquals("MR", RadiologyConcepts.modalityFor(OTHER, "MRI brain"));
        assertEquals("XR", RadiologyConcepts.modalityFor(OTHER, "Chest X-ray"));
        assertEquals("XR", RadiologyConcepts.modalityFor(OTHER, null));
        assertEquals("XR", RadiologyConcepts.modalityFor(null, null));
    }

    @Test
    void theNameHeuristicIgnoresAccents() {
        assertEquals("US", RadiologyConcepts.modalityFor(OTHER, "Échographie abdominale"));
        assertEquals("US", RadiologyConcepts.modalityFor(OTHER, "ÉCHOGRAPHIE PELVIENNE"));
        assertEquals("US", RadiologyConcepts.modalityFor(OTHER, "Echocardiographie"));
    }

    @Test
    void configuredListReplacesTheDefault() {
        RadiologyConcepts concepts = new RadiologyConcepts(" " + RX02 + " , " + OTHER + ",");

        assertEquals(new LinkedHashSet<>(Arrays.asList(RX02, OTHER)), concepts.getUuids());
        assertTrue(concepts.contains(OTHER));
        assertTrue(concepts.contains(RX02));
        // Replaces, not adds to: RX01 is in the default but not in this list.
        assertFalse(concepts.contains(RX01));
    }

    @Test
    void blankConfigurationFallsBackToTheDefault() {
        for (String blank : new String[] {"", "   ", ",", " , ,"}) {
            RadiologyConcepts concepts = new RadiologyConcepts(blank);
            assertEquals(DEFAULT_SINCE_304, concepts.getUuids(), "for '" + blank + "'");
            assertTrue(concepts.contains(RX01));
        }
    }

    @Test
    void configurationWithAnythingThatIsNotAUuidFallsBackToTheWholeDefault() {
        // One typo must not leave a partial list: that would drop the mistyped concept in silence.
        RadiologyConcepts concepts = new RadiologyConcepts(RX02 + ",RX01," + OTHER);

        assertEquals(DEFAULT_SINCE_304, concepts.getUuids());
        assertTrue(concepts.contains(RX01));
        assertFalse(concepts.contains(OTHER));
    }

    @Test
    void theListIsNeverEmpty() {
        for (String value : new String[] {null, "", ",", "not-a-uuid", RX01}) {
            assertFalse(new RadiologyConcepts(value).getUuids().isEmpty(), "for '" + value + "'");
        }
    }

    @Test
    void nonRadiologyOrdersAreNotMatched() {
        RadiologyConcepts concepts = new RadiologyConcepts();

        assertFalse(concepts.contains(null));
        assertFalse(concepts.contains(""));
        assertFalse(concepts.contains(OTHER));
        assertTrue(concepts.contains(RX01));
    }

    @Test
    void theEnvironmentVariableRadiologyConceptUuidsResolvesTheProperty() {
        // How the value reaches the container: compose sets RADIOLOGY_CONCEPT_UUIDS, and Spring's
        // environment lookup maps it onto radiology.concept.uuids, which EIPAppConfig reads. eip-odoo-openmrs reads the same variable.
        StandardEnvironment environment = new StandardEnvironment();
        environment
                .getPropertySources()
                .replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Collections.<String, Object>singletonMap("RADIOLOGY_CONCEPT_UUIDS", RX02)));

        String resolved = environment.resolvePlaceholders("${" + RadiologyConcepts.PROPERTY + ":}");

        assertEquals(RX02, resolved);
        assertEquals(Collections.singleton(RX02), new RadiologyConcepts(resolved).getUuids());
    }
    @Test
    void anXrayIsScheduledAsDxByDefault() {
        // UVL-EMR#424: the X-ray unit encodes its X-rays as DX; an entry labelled XR is skipped by its query.
        RadiologyConcepts concepts = new RadiologyConcepts();

        assertEquals("DX", concepts.getXrayModality());
        assertEquals("DX", concepts.modalityOf(RX01, "RX01 - Chest X-ray"));
        assertEquals("DX", concepts.modalityOf("d0b5d4a0-1006-0000-0000-000000000001", "Spine"));
        // The name heuristic's X-ray fallback goes the same way.
        assertEquals("DX", concepts.modalityOf(OTHER, "Chest X-ray"));
        assertEquals("DX", concepts.modalityOf(null, null));
    }

    @Test
    void ultrasoundAndCtAreNotAffectedByTheXrayModality() {
        RadiologyConcepts concepts = new RadiologyConcepts(null, "CR");

        assertEquals("US", concepts.modalityOf(EC01, "EC01 - Abdominal"));
        assertEquals("US", concepts.modalityOf(EC02, "Gastrointestinal"));
        assertEquals("CT", concepts.modalityOf(RX07, "RX07 - Head"));
        assertEquals("MR", concepts.modalityOf(OTHER, "MRI brain"));
        assertEquals("CR", concepts.modalityOf(RX01, "RX01 - Chest X-ray"));
    }

    @Test
    void theXrayModalityIsConfigurableAndUpperCased() {
        assertEquals("CR", new RadiologyConcepts(null, " cr ").getXrayModality());
        assertEquals("XR", new RadiologyConcepts(null, "XR").getXrayModality());
    }

    @Test
    void aBlankOrInvalidXrayModalityFallsBackToDx() {
        for (String value : new String[] {null, "", "   ", "D-X", "DIGITAL RADIOGRAPHY X", "DX;CR"}) {
            assertEquals("DX", new RadiologyConcepts(null, value).getXrayModality(), "for '" + value + "'");
        }
    }

    @Test
    void theEnvironmentVariableOrthancWorklistXrayModalityResolvesTheProperty() {
        StandardEnvironment environment = new StandardEnvironment();
        environment
                .getPropertySources()
                .replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Collections.<String, Object>singletonMap("ORTHANC_WORKLIST_XRAY_MODALITY", "CR")));

        String resolved = environment.resolvePlaceholders("${" + RadiologyConcepts.XRAY_MODALITY_PROPERTY + ":}");

        assertEquals("CR", resolved);
        assertEquals("CR", new RadiologyConcepts(null, resolved).getXrayModality());
    }
}
