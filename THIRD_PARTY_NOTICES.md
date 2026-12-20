# Third-party notices

Relay uses open-source libraries. The main direct dependencies and their licenses:

| Component | Version | License |
|---|---|---|
| `org.signal:libsignal-android` (Signal Protocol implementation) | 0.86.5 | AGPL-3.0 |
| AndroidX / Jetpack Compose / Material 3 | 2024.06 BOM, etc. | Apache-2.0 |
| Kotlin standard library / coroutines | 2.0.x | Apache-2.0 |
| OkHttp | 4.12.0 | Apache-2.0 |
| Eclipse Paho MQTT client | 1.2.5 | Eclipse Public License / Eclipse Distribution License |
| ZXing Android Embedded | 4.3.0 | Apache-2.0 |

These dependencies are fetched by Gradle at build time and are not vendored in this repository.

`libsignal-android` is licensed under the GNU Affero General Public License v3.0; as a consequence this project is distributed under AGPL-3.0 (see `LICENSE`). For the exact license of each transitive dependency, inspect the POM/license files in the Gradle cache or the upstream repositories.
