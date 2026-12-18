/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.models.series;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class Series {

    @JsonProperty("ID")
    public String id;

    @JsonProperty("Instances")
    public List<String> instances;

    @JsonProperty("MainDicomTags")
    public SeriesMainDicomTags mainDicomTags;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SeriesMainDicomTags {

        @JsonProperty("Modality")
        public String modality;

        @JsonProperty("SeriesDescription")
        public String seriesDescription;

        @JsonProperty("SeriesInstanceUID")
        public String seriesInstanceUID;

        @JsonProperty("SeriesNumber")
        public String seriesNumber;
    }
}
