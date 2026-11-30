package com.example.vpn.tun

import android.os.ParcelFileDescriptor
import com.example.domain.models.EngineTuningConfig
import com.example.domain.models.TunEngineMode

sealed interface TunBackendStartResult {
    data object Started : TunBackendStartResult
    data class Failed(
        val reason: String,
        val originalTunFdIntact: Boolean,
        val cause: Throwable? = null
    ) : TunBackendStartResult
}

interface TunPacketBackend {
    val backendName: String
    val mode: TunEngineMode

    suspend fun start(tunFd: ParcelFileDescriptor): TunBackendStartResult
    fun updateTuning(config: EngineTuningConfig)
    suspend fun stop()
}
