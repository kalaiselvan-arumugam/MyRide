package com.kalaiselvan.ride.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kalaiselvan.ride.R
import com.kalaiselvan.ride.theme.*

/**
 * In-app Open-Source Licenses, Third-Party Attributions, Trademark & Privacy Notice modal.
 * Satisfies GPL-3.0 Appropriate Legal Notices, BSD-2-Clause/MIT attribution, OSM/Ola map credits,
 * and non-affiliation disclosures.
 */
@Composable
fun OpenSourceLicensesDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val repoUrl = stringResource(R.string.github_repo_url)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = true,
            dismissOnBackPress = true
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.88f))
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight()
                    .clip(RoundedCornerShape(24.dp))
                    .background(BgCard)
                    .border(1.dp, Color(0xFF2C3440), RoundedCornerShape(24.dp))
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "LICENSES & LEGAL NOTICES",
                    color = RpmGreen,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.5.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "Open Source, Trademarks & Privacy",
                    color = TextMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(14.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(BgDark)
                        .border(1.dp, Color(0xFF1E242C), RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    NoticeSection(
                        title = "1. MyRide License (GNU GPL v3.0)",
                        body = "Copyright (c) Kalaiselvan Arumugam & Contributors.\n" +
                                "This program is free software: you may redistribute and/or modify it under the terms of the GNU General Public License v3.0. " +
                                "This program is distributed in the hope that it will be useful, WITHOUT ANY WARRANTY, without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.\n" +
                                "Source & full LICENSE: $repoUrl"
                    )

                    NoticeSection(
                        title = "2. Leaflet v1.9.4 (BSD-2-Clause)",
                        body = "Copyright (c) 2010-2023 Vladimir Agafonkin; Copyright (c) 2010-2011 CloudMade.\n" +
                                "Redistribution and use in source and binary forms, with or without modification, are permitted provided the copyright notice, conditions, and standard BSD-2-Clause disclaimer are retained. Provided AS IS without warranty."
                    )

                    NoticeSection(
                        title = "3. @tomickigrzegorz/leaflet-rotate v0.3.0 (MIT)",
                        body = "Copyright (c) @tomickigrzegorz and contributors.\n" +
                                "Licensed under the MIT License. Permission is granted free of charge subject to retention of the copyright and permission notices. Provided AS IS without warranty."
                    )

                    NoticeSection(
                        title = "4. AndroidX, Jetpack Compose & Kotlin (Apache-2.0)",
                        body = "Uses AndroidX / Jetpack Compose (The Android Open Source Project) and Kotlin standard libraries (JetBrains s.r.o.), licensed under the Apache License, Version 2.0."
                    )

                    NoticeSection(
                        title = "5. Map Tiles & Navigation Data Attribution",
                        body = "• OpenStreetMap tiles: © OpenStreetMap contributors (ODbL / CC-BY-SA).\n" +
                                "• Ola Maps: Tiles, place search, and routing (when enabled with your API key) are subject to Ola Maps Terms of Use."
                    )

                    NoticeSection(
                        title = "6. Trademarks & Non-Affiliation",
                        body = "MyRide is an independent open-source companion app and is NOT affiliated with, sponsored by, or endorsed by Kawasaki Heavy Industries, Ltd. or its subsidiaries. " +
                                "Product names and system designations (e.g., Z900, Ninja, Versys, ZX-10R, ZX-6R, KTRC, KQS) are referenced solely for nominative compatibility identification."
                    )

                    NoticeSection(
                        title = "7. Privacy & Local Data Handling",
                        body = "All vehicle telemetry, VIN/MAC identifiers, parked GPS coordinates, ride breadcrumbs, maintenance receipts, and encrypted backups are stored strictly locally on your device. " +
                                "MyRide has no analytics, ads, or developer telemetry servers. Network calls occur only for user-configured Ola Maps requests, OpenStreetMap/Ola map tiles, shared-link resolution, and GitHub update checks."
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ChipBg)
                        .border(1.dp, ChipBorder, RoundedCornerShape(12.dp))
                        .clickable {
                            try {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("$repoUrl/blob/main/LICENSE"))
                                context.startActivity(intent)
                            } catch (_: Exception) {}
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "VIEW FULL GPL-3.0 LICENSE ON GITHUB",
                        color = RpmGreen,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x22FFFFFF))
                        .clickable { onDismiss() }
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "CLOSE",
                        color = TextMain,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun NoticeSection(
    title: String,
    body: String
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            color = TextMain,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = body,
            color = TextMuted,
            fontSize = 10.5.sp,
            lineHeight = 14.5.sp,
            modifier = Modifier.padding(top = 3.dp)
        )
    }
}
