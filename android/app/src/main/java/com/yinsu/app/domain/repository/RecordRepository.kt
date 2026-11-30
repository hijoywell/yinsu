package com.yinsu.app.domain.repository

import com.yinsu.app.data.remote.ApiService
import com.yinsu.app.data.remote.dto.RecordStatusDto
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RecordRepository @Inject constructor(
    private val service: ApiService,
) {
    suspend fun status(): RecordStatusDto? = runCatching { service.recordStatus() }.getOrNull()

    suspend fun start(
        mode: String,
        sampleRate: Int,
        beamforming: Boolean,
        denoise: Boolean,
        doa: Boolean,
    ): Result<Map<String, String>> = runCatching {
        service.recordStart(
            mode = mode,
            sampleRate = sampleRate,
            beamforming = beamforming,
            denoise = denoise,
            doa = doa,
        )
    }

    suspend fun stop(): Result<Map<String, String>> = runCatching { service.recordStop() }
}
