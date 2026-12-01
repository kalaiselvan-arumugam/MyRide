# Third-Party Notices & Open-Source Attributions

MyRide is licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) for the full license text.

This project bundles or depends on the following third-party open-source components and map data services:

---

## 1. Bundled Assets

### Leaflet (v1.9.4)
- **Source:** https://leafletjs.com
- **Files:** `app/src/main/assets/leaflet/leaflet.js`, `app/src/main/assets/leaflet/leaflet.css`
- **Copyright:** Copyright (c) 2010-2023 Vladimir Agafonkin; Copyright (c) 2010-2011 CloudMade
- **License:** **BSD-2-Clause License** (https://opensource.org/licenses/BSD-2-Clause)
- **Summary:** Redistribution and use in source and binary forms, with or without modification, are permitted provided that the above copyright notice, this list of conditions, and the standard BSD-2-Clause warranty disclaimer are retained. Provided "AS IS" without warranty.

### @tomickigrzegorz/leaflet-rotate (v0.3.0)
- **Package:** `@tomickigrzegorz/leaflet-rotate` v0.3.0
- **Files:** `app/src/main/assets/leaflet/leaflet-rotate.js`, `app/src/main/assets/leaflet/leaflet-rotate.css`
- **Copyright:** Copyright (c) @tomickigrzegorz and contributors
- **License:** **MIT License** (https://opensource.org/licenses/MIT)
- **Summary:** Permission is granted, free of charge, to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies, provided the copyright notice and permission notice are included in all copies or substantial portions of the software. Provided "AS IS" without warranty.

---

## 2. Android & Kotlin Libraries

The compiled application links against standard Android Jetpack, AndroidX, and Kotlin runtime libraries:
- `androidx.core:core-ktx`, `androidx.activity:activity-compose`, `androidx.lifecycle:*`, `androidx.documentfile:documentfile`, `androidx.compose.*`
  - **Copyright:** The Android Open Source Project
  - **License:** **Apache-2.0** (https://www.apache.org/licenses/LICENSE-2.0)
- `org.jetbrains.kotlin:*`
  - **Copyright:** JetBrains s.r.o. and Kotlin Programming Language contributors
  - **License:** **Apache-2.0** (https://www.apache.org/licenses/LICENSE-2.0)

*Note on test-only dependencies:* `junit:junit` (EPL-1.0), `org.jetbrains.kotlinx:kotlinx-coroutines-test` (Apache-2.0), and `org.json:json` (JSON License) are declared strictly under `testImplementation` for local unit testing and are **not** packaged into the release APK.

---

## 3. Map Tiles & Data Attribution

- **OpenStreetMap:** Map tiles served from `tile.openstreetmap.org` are `© OpenStreetMap contributors` and licensed under the Open Data Commons Open Database License (ODbL) / CC-BY-SA (https://www.openstreetmap.org/copyright).
- **Ola Maps:** Interactive tiles, geocoding, and routing when configured with a user-supplied API key are provided via Ola Maps (`api.olamaps.io`) subject to Ola Maps Terms of Use.

---

## 4. Trademarks & Non-Affiliation

MyRide is an independent community project and is not affiliated with, sponsored by, or endorsed by Kawasaki Heavy Industries, Ltd. or its subsidiaries. All motorcycle brand names, model codes, and third-party app names are used solely for nominative compatibility identification.
