package com.example.domain.models

/**
 * Explicit loading/decryption state for profile secrets stored in the encrypted vault.
 * Distinguishes between still loading, legitimately loaded (empty or non-empty), and decryption/IO failure
 * so decryption errors are never treated as an empty password and never trigger destructive deletion.
 */
sealed interface SecretsLoadState {
    data object Loading : SecretsLoadState

    data class Loaded(
        val secrets: ProfileSecrets,
        val hasStoredVaultEntry: Boolean = secrets.hasAnyVaultMaterial()
    ) : SecretsLoadState

    data class Error(
        val reason: String,
        val hasStoredVaultEntry: Boolean = true
    ) : SecretsLoadState
}
