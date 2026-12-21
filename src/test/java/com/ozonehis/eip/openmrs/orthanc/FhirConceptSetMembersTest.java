/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashSet;
import org.hl7.fhir.r4.model.ValueSet;
import org.junit.jupiter.api.Test;

/** Reading an OpenMRS concept set's members from its FHIR ValueSet. */
class FhirConceptSetMembersTest {

    private static final String XRAY = "a1b2c3d4-0001-4000-8000-000000000001";

    private static final String ULTRASOUND = "a1b2c3d4-0002-4000-8000-000000000002";

    /** Shaped like OpenMRS FHIR2's ValueSetTranslatorImpl output for a concept set. */
    private static ValueSet openmrsValueSet() {
        ValueSet valueSet = new ValueSet();
        ValueSet.ConceptSetComponent byUuid = valueSet.getCompose().addInclude();
        byUuid.addConcept().setCode(XRAY).setDisplay("Chest X-ray");
        byUuid.addConcept().setCode(ULTRASOUND).setDisplay("Abdominal ultrasound");
        // A member that is itself a set is a reference, not a concept: not followed.
        byUuid.addValueSet("ValueSet/0f6e7d4c-1b2a-4c3d-8e9f-a0b1c2d3e4f5");
        // The members' mappings, one include per source with a system: not uuids, skipped.
        ValueSet.ConceptSetComponent ciel = valueSet.getCompose().addInclude();
        ciel.setSystem("https://cielterminology.org");
        ciel.addConcept().setCode("165065");
        return valueSet;
    }

    @Test
    void membersAreTheUuidsOfTheIncludeWithoutASystem() {
        assertEquals(
                new LinkedHashSet<>(Arrays.asList(XRAY, ULTRASOUND)),
                FhirConceptSetMembers.membersOf(openmrsValueSet()));
    }

    @Test
    void aValueSetWithoutComposeHasNoMembers() {
        assertTrue(FhirConceptSetMembers.membersOf(new ValueSet()).isEmpty());
        assertTrue(FhirConceptSetMembers.membersOf(null).isEmpty());
    }
}
