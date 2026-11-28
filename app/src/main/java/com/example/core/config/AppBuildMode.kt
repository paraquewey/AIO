package com.example.core.config

import com.example.BuildConfig

object AppBuildMode {
    val isAdminMode: Boolean
        get() = BuildConfig.IS_ADMIN_MODE

    const val DEFAULT_GITHUB_REPOSITORY = "paraquewey/AIO"
    const val DEFAULT_GITHUB_BRANCH = "main"
    const val DEFAULT_CATALOG_PATH = "catalog/servers_catalog.json"
    const val DEFAULT_RAW_CATALOG_URL =
        "https://raw.githubusercontent.com/paraquewey/AIO/main/catalog/servers_catalog.json"
}
