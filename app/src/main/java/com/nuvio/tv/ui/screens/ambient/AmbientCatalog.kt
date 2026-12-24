package com.nuvio.tv.ui.screens.ambient

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.repository.isHouseholdDiscoveryBase
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.catalogRowLegacyKey
import com.nuvio.tv.ui.screens.home.isForeignHomeRow
import com.nuvio.tv.ui.screens.home.shouldShowOnHome

data class AmbientCatalog(
    val key: String,
    val title: String,
    val source: String,
    val addon: Addon,
    val catalog: CatalogDescriptor
)

internal fun List<Addon>.ambientCatalogs(): List<AmbientCatalog> = flatMap { addon ->
    addon.catalogs
        .filterNot { catalog -> catalog.extra.any { it.isRequired } }
        .map { catalog ->
            AmbientCatalog(
                key = catalogRowLegacyKey(addon.id, catalog.apiType, catalog.id),
                title = catalog.name,
                source = addon.displayName,
                addon = addon,
                catalog = catalog
            )
        }
}

/** The household's own Home rows; empty when the profile does not have Discovery. */
internal fun List<Addon>.householdAmbientCatalogs(
    origin: String = BuildConfig.MKBTV_DISCOVERY_ORIGIN
): List<AmbientCatalog> {
    if (none { isHouseholdDiscoveryBase(it.baseUrl, origin) }) return emptyList()
    return filterNot { isForeignHomeRow(it.baseUrl, this, origin) }
        .ambientCatalogs()
        .filter { it.catalog.shouldShowOnHome() }
}
