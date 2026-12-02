package com.example.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.model.MetadataSearchEngine
import com.example.ui.theme.LocalPhotonColors

/**
 * Reusable search provider toggle bar for metadata auto-complete supporting
 * immediate toggling between All, Google, Bing, and Yandex search providers
 * (plus Catalogs-only mode and 1-tap external browser lookup).
 */
@Composable
fun MetadataSearchEngineBar(
    selectedEngine: MetadataSearchEngine,
    query: String,
    onSelectEngine: (MetadataSearchEngine) -> Unit,
    modifier: Modifier = Modifier,
    showExternalBrowserRow: Boolean = true
) {
    val photonColors = LocalPhotonColors.current
    val context = LocalContext.current

    val primaryProviders = listOf(
        MetadataSearchEngine.ALL,
        MetadataSearchEngine.GOOGLE,
        MetadataSearchEngine.BING,
        MetadataSearchEngine.YANDEX
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.TravelExplore,
                    contentDescription = "Search provider",
                    tint = photonColors.photonGlow,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = "SEARCH PROVIDER",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val catalogsSelected = selectedEngine == MetadataSearchEngine.MUSIC_CATALOGS
            FilterChip(
                selected = catalogsSelected,
                onClick = {
                    onSelectEngine(
                        if (catalogsSelected) MetadataSearchEngine.ALL
                        else MetadataSearchEngine.MUSIC_CATALOGS
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.LibraryMusic,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                },
                label = {
                    Text(
                        text = "Catalogs Only",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (catalogsSelected) FontWeight.Bold else FontWeight.Medium
                        )
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = photonColors.nebulaAccent.copy(alpha = 0.2f),
                    selectedLabelColor = photonColors.nebulaAccent,
                    selectedLeadingIconColor = photonColors.nebulaAccent
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = catalogsSelected,
                    borderColor = photonColors.cardBorder,
                    selectedBorderColor = photonColors.nebulaAccent
                ),
                modifier = Modifier.testTag("metadata_engine_chip_music_catalogs")
            )
        }

        // Full-width segmented provider toggle: All | Google | Bing | Yandex
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("metadata_provider_segmented_toggle")
        ) {
            primaryProviders.forEachIndexed { index, provider ->
                val isSelected = selectedEngine == provider
                SegmentedButton(
                    selected = isSelected,
                    onClick = { onSelectEngine(provider) },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = primaryProviders.size
                    ),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = photonColors.photonGlow.copy(alpha = 0.22f),
                        activeContentColor = photonColors.photonGlow,
                        activeBorderColor = photonColors.photonGlow,
                        inactiveBorderColor = photonColors.cardBorder
                    ),
                    label = {
                        Text(
                            text = provider.shortLabel,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    modifier = Modifier.testTag("metadata_engine_chip_${provider.name.lowercase()}")
                )
            }
        }

        if (showExternalBrowserRow && query.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Public,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "Open web results:",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                listOf(
                    MetadataSearchEngine.GOOGLE,
                    MetadataSearchEngine.BING,
                    MetadataSearchEngine.YANDEX
                ).forEach { webEngine ->
                    Surface(
                        onClick = {
                            runCatching {
                                val intent = Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse(webEngine.buildExternalSearchUrl(query))
                                )
                                context.startActivity(intent)
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        border = BorderStroke(0.75.dp, photonColors.cardBorder),
                        modifier = Modifier.testTag("metadata_open_web_${webEngine.name.lowercase()}")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = webEngine.shortLabel,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = "Search on ${webEngine.label}",
                                tint = photonColors.photonGlow,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
