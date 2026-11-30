package com.example.core.network

import com.example.domain.models.SplitTunnelMode

data class SplitTunnelPlan(
    val allowedPackages: List<String>,
    val disallowedPackages: List<String>,
    val fallbackWarning: String? = null
)

/**
 * Computes mutually exclusive package lists for VpnService.Builder.
 * Android forbids calling both addAllowedApplication() and addDisallowedApplication()
 * on the same Builder instance (throws UnsupportedOperationException).
 */
object VpnSplitTunnelHelper {

    fun computePlan(
        selfPackageName: String,
        mode: SplitTunnelMode,
        selectedPackages: List<String>
    ): SplitTunnelPlan {
        val cleanedSelected = selectedPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != selfPackageName }
            .distinct()

        return when (mode) {
            SplitTunnelMode.ALL_APPS -> SplitTunnelPlan(
                allowedPackages = emptyList(),
                disallowedPackages = listOf(selfPackageName)
            )
            SplitTunnelMode.EXCLUDE_SELECTED -> SplitTunnelPlan(
                allowedPackages = emptyList(),
                disallowedPackages = (listOf(selfPackageName) + cleanedSelected).distinct()
            )
            SplitTunnelMode.INCLUDE_SELECTED -> {
                if (cleanedSelected.isEmpty()) {
                    // Never leave both lists empty, or AIO's own sockets could loop back into TUN.
                    SplitTunnelPlan(
                        allowedPackages = emptyList(),
                        disallowedPackages = listOf(selfPackageName),
                        fallbackWarning = "Modo INCLUDE_SELECTED sin apps seleccionadas; aplicando exclusión segura de la app."
                    )
                } else {
                    SplitTunnelPlan(
                        allowedPackages = cleanedSelected,
                        disallowedPackages = emptyList()
                    )
                }
            }
        }
    }
}
