<p align="center">
    <a href="https://docs.ozone-his.com/"><img src="https://raw.githubusercontent.com/ozone-his/.github/refs/heads/main/profile/ozone-logo.png" alt="Ozone" width="30%"/></a>
</p>

<h3 align="center">The Instant HIS</h3>

<p align="center">
    Welcome to Ozone's open-source repositories!
    <br/>Engage with the Ozone community and access useful resources below:
</p>

<h3 align="center">
    <a href="https://docs.ozone-his.com/">Docs</a>&nbsp;&nbsp;&nbsp;&nbsp;•&nbsp;&nbsp;&nbsp;&nbsp;<a href="https://talk.openmrs.org/c/software/ozone-his/70">Forum</a>&nbsp;&nbsp;&nbsp;&nbsp;•&nbsp;&nbsp;&nbsp;&nbsp;<a href="https://openmrs.slack.com/archives/C02PYQD5D0A">Chat Room</a>
</h3>

## OpenMRS and Orthanc integration

Apache Camel routes that link an OpenMRS patient chart with the Orthanc PACS:

- a study received by Orthanc is attached to the chart of its patient;
- an active radiology order in OpenMRS becomes an entry of Orthanc's modality worklist;
- a structured report (DICOM SR) saved from the viewer is recorded as the result of its order;
- when a study is deleted from Orthanc, what was written to the chart for it is removed.

### Configuration

All properties are documented in [`application.properties`](src/main/resources/config/application.properties).
The ones below are optional, and their defaults leave the corresponding behaviour off or neutral.

|                Property                 |          Environment variable           |          Default          |                                                                     Description                                                                      |
|-----------------------------------------|-----------------------------------------|---------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------|
| `orthanc.oauth.enabled`                 | `ORTHANC_OAUTH_ENABLED`                 | `false`                   | Authenticate to Orthanc with an OAuth2 token in a `token` header instead of Basic credentials.                                                       |
| `radiology.concept.set.uuid`            | `RADIOLOGY_CONCEPT_SET_UUID`            | empty                     | Concept set whose members are the radiology concepts.                                                                                                |
| `radiology.concept.set.cache.seconds`   | `RADIOLOGY_CONCEPT_SET_CACHE_SECONDS`   | `600`                     | How long the members of that set are cached.                                                                                                         |
| `radiology.concept.uuids`               | `RADIOLOGY_CONCEPT_UUIDS`               | empty                     | The radiology concepts as a comma-separated list, used when no set is configured or readable. With no set and no list, no worklist entry is created. |
| `radiology.concept.modalities`          | `RADIOLOGY_CONCEPT_MODALITIES`          | empty                     | `<concept uuid>:<modality>` pairs. Without a pair the modality is read from the name of the order (CT, US, MR).                                      |
| `orthanc.worklist.xray.modality`        | `ORTHANC_WORKLIST_XRAY_MODALITY`        | `DX`                      | Modality of an order that is neither mapped nor recognised by name.                                                                                  |
| `orthanc.worklist.station.aet`          | `ORTHANC_WORKLIST_STATION_AET`          | `ORTHANC`                 | ScheduledStationAETitle of the worklist entries: the AE title of the modality.                                                                       |
| `orthanc.worklist.payment.gate.enabled` | `ORTHANC_WORKLIST_PAYMENT_GATE_ENABLED` | `false`                   | Create the worklist entry only once the order has an accepted FHIR Task based on it.                                                                 |
| `openmrs.fhir.read.timeout.seconds`     | `OPENMRS_FHIR_READ_TIMEOUT_SECONDS`     | `120`                     | Read timeout of the worklist poll's calls to OpenMRS.                                                                                                |
| `eip.study.note.concept`                | `EIP_STUDY_NOTE_CONCEPT`                | empty                     | Text concept of a note Observation created when a study is received. Empty: no note.                                                                 |
| `orthanc.study.received.note`           | `ORTHANC_STUDY_RECEIVED_NOTE`           | `Imaging study received.` | Text of that note.                                                                                                                                   |
| `orthanc.report.author.enabled`         | `ORTHANC_REPORT_AUTHOR_ENABLED`         | `false`                   | Add the name of the user who saved a report (needs Orthanc OAuth, the authorization plugin's audit log and Keycloak).                                |

### Build

```bash
mvn clean verify
```

