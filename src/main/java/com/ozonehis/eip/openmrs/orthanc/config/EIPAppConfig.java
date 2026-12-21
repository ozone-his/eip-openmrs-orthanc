/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.config;

import ca.uhn.fhir.rest.client.api.IGenericClient;
import com.ozonehis.eip.openmrs.orthanc.FhirConceptSetMembers;
import com.ozonehis.eip.openmrs.orthanc.RadiologyConcepts;
import java.time.Clock;
import java.time.Duration;
import org.openmrs.eip.app.config.AppConfig;
import org.openmrs.eip.fhir.spring.OpenmrsFhirAppConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Import the {@link AppConfig} class to ensure that the required beans are created.
 */
@Configuration
@Import({AppConfig.class, OpenmrsFhirAppConfig.class})
public class EIPAppConfig {

    /**
     * The radiology concepts (see {@link RadiologyConcepts}): the members of the concept set
     * RADIOLOGY_CONCEPT_SET_UUID when it is set, read from OpenMRS FHIR and cached, otherwise
     * RADIOLOGY_CONCEPT_UUIDS; with neither, none, and no worklist entry is created. Empty defaults
     * mean "unset".
     */
    @Bean
    public RadiologyConcepts radiologyConcepts(
            @Value("${" + RadiologyConcepts.PROPERTY + ":}") String configured,
            @Value("${" + RadiologyConcepts.MODALITIES_PROPERTY + ":}") String modalities,
            @Value("${" + RadiologyConcepts.XRAY_MODALITY_PROPERTY + ":}") String xrayModality,
            @Value("${" + RadiologyConcepts.SET_PROPERTY + ":}") String conceptSetUuid,
            @Value("${" + RadiologyConcepts.CACHE_SECONDS_PROPERTY + ":" + RadiologyConcepts.DEFAULT_CACHE_SECONDS
                            + "}")
                    long cacheSeconds,
            IGenericClient openmrsFhirClient) {
        return new RadiologyConcepts(
                configured,
                modalities,
                xrayModality,
                conceptSetUuid,
                new FhirConceptSetMembers(openmrsFhirClient),
                Duration.ofSeconds(cacheSeconds),
                Clock.systemUTC());
    }
}
