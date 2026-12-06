package com.example.engine3d

import com.example.data.QualityPreference
import com.example.data.TargetFpsMode

enum class QualityTier(
    val label: String,
    val renderScale: Float,
    val drawDistance: Float,
    val maxDynamicLights: Int,
    val enableParticles: Boolean,
    val enableShadows: Boolean = true,
    val volumetricFogLayers: Int = 12,
    val textureSizePx: Int = 256,
    /** Pós-processamento de realismo; só ligado nos níveis que aguentam a memória/GPU. */
    val enableBloom: Boolean = false,
    val enableAmbientOcclusion: Boolean = false,
    val enableVignette: Boolean = false,
) {
    ULTRA("Ultra", 1.00f, 44f, 4, true, enableShadows = true, volumetricFogLayers = 18, textureSizePx = 512, enableBloom = true, enableAmbientOcclusion = true, enableVignette = true),
    HIGH("Alta", 0.85f, 34f, 3, true, enableShadows = true, volumetricFogLayers = 12, textureSizePx = 256, enableBloom = true, enableVignette = true),
    MEDIUM("Média", 0.70f, 25f, 2, true, enableShadows = true, volumetricFogLayers = 6, textureSizePx = 128, enableVignette = true),
    LOW("Baixa", 0.55f, 18f, 1, false, enableShadows = false, volumetricFogLayers = 0, textureSizePx = 128),
    /** Para celulares com ~2 GB de RAM: resolução e texturas mínimas, sem sombras, neblina nem pós-processamento. */
    ECO("Econômica", 0.45f, 14f, 1, false, enableShadows = false, volumetricFogLayers = 0, textureSizePx = 128);

    fun stepDown(): QualityTier = when (this) {
        ULTRA -> HIGH
        HIGH -> MEDIUM
        MEDIUM -> LOW
        LOW -> ECO
        ECO -> ECO
    }

    fun stepUp(): QualityTier = when (this) {
        ECO -> LOW
        LOW -> MEDIUM
        MEDIUM -> HIGH
        HIGH -> ULTRA
        ULTRA -> ULTRA
    }
}

/** Teto de qualidade conforme a RAM total do aparelho (em MB). */
fun maxTierForDeviceRam(totalRamMb: Long, isLowRamDevice: Boolean): QualityTier = when {
    isLowRamDevice || totalRamMb <= 2560 -> QualityTier.LOW
    totalRamMb <= 3584 -> QualityTier.MEDIUM
    totalRamMb <= 5120 -> QualityTier.HIGH
    else -> QualityTier.ULTRA
}

data class PerformanceTelemetry(
    val currentFps: Int = 60,
    val targetFps: Int = 60,
    val activeQuality: QualityTier = QualityTier.HIGH,
    val frameTimeMs: Float = 16.6f,
    val deviceMaxRefreshHz: Int = 60,
)

class AutoQualityController(
    private var deviceMaxHz: Int = 60,
) {
    var targetMode: TargetFpsMode = TargetFpsMode.AUTO
    var qualityPreference: QualityPreference = QualityPreference.AUTO

    var activeTier: QualityTier = QualityTier.HIGH
        private set

    /** Melhor nível permitido neste aparelho (limitado pela RAM). Ordem do enum: ULTRA é o melhor. */
    var maxTier: QualityTier = QualityTier.ULTRA
        private set

    private var frameCount = 0
    private var accumulatedTimeSec = 0.0
    private var lowPerfDurationSec = 0.0
    private var highHeadroomDurationSec = 0.0
    private var lastReportedFps = 60
    private var lastAvgFrameMs = 16.6f

    fun updateDeviceMaxHz(maxHz: Int) {
        deviceMaxHz = maxHz.coerceIn(30, 144)
    }

    fun effectiveTargetFps(): Int {
        val desired = when (targetMode) {
            TargetFpsMode.AUTO -> when {
                deviceMaxHz >= 115 -> 120
                deviceMaxHz >= 85 -> 90
                else -> 60
            }
            TargetFpsMode.FPS_120 -> 120
            TargetFpsMode.FPS_90 -> 90
            TargetFpsMode.FPS_60 -> 60
            TargetFpsMode.FPS_30 -> 30
        }
        return desired.coerceAtMost(deviceMaxHz.coerceAtLeast(30))
    }

    private fun capToDevice(tier: QualityTier): QualityTier =
        if (tier.ordinal < maxTier.ordinal) maxTier else tier

    /**
     * Define o teto de qualidade pela RAM do aparelho. Em celulares de ~2 GB o jogo começa no
     * nível ECO e, no modo automático, só sobe até LOW se houver folga de FPS.
     */
    fun configureForDevice(totalRamMb: Long, isLowRamDevice: Boolean) {
        maxTier = maxTierForDeviceRam(totalRamMb, isLowRamDevice)
        activeTier = if (maxTier.ordinal >= QualityTier.LOW.ordinal) QualityTier.ECO else capToDevice(activeTier)
    }

    fun configurePreference(fpsMode: TargetFpsMode, qualityPref: QualityPreference) {
        targetMode = fpsMode
        qualityPreference = qualityPref
        when (qualityPref) {
            QualityPreference.ULTRA -> activeTier = capToDevice(QualityTier.ULTRA)
            QualityPreference.HIGH -> activeTier = capToDevice(QualityTier.HIGH)
            QualityPreference.MEDIUM -> activeTier = capToDevice(QualityTier.MEDIUM)
            QualityPreference.LOW -> activeTier = capToDevice(QualityTier.LOW)
            QualityPreference.AUTO -> {
                // Keep current auto tier or initialize sensible tier
                if (effectiveTargetFps() >= 90 && activeTier == QualityTier.ULTRA) {
                    activeTier = QualityTier.HIGH
                }
                activeTier = capToDevice(activeTier)
            }
        }
    }

    /**
     * Records a rendered frame delta and dynamically scales graphic quality if in AUTO mode.
     * Returns true if the active QualityTier changed (e.g. to resize GLSurfaceView fixed resolution).
     */
    fun recordFrame(deltaSec: Double): Boolean {
        val clamped = deltaSec.coerceIn(0.001, 0.25)
        frameCount++
        accumulatedTimeSec += clamped

        if (accumulatedTimeSec < 0.5) return false

        val avgFps = (frameCount / accumulatedTimeSec).toFloat()
        lastAvgFrameMs = ((accumulatedTimeSec / frameCount) * 1000.0).toFloat()
        lastReportedFps = avgFps.toInt().coerceAtLeast(1)

        val windowSec = accumulatedTimeSec
        frameCount = 0
        accumulatedTimeSec = 0.0

        if (qualityPreference != QualityPreference.AUTO) return false

        val target = effectiveTargetFps().toFloat()
        var tierChanged = false

        if (avgFps < target * 0.86f) {
            lowPerfDurationSec += windowSec
            highHeadroomDurationSec = 0.0
            if (lowPerfDurationSec >= 1.5) {
                val next = activeTier.stepDown()
                if (next != activeTier) {
                    activeTier = next
                    tierChanged = true
                }
                lowPerfDurationSec = 0.0
            }
        } else if (avgFps >= target * 0.96f) {
            highHeadroomDurationSec += windowSec
            lowPerfDurationSec = 0.0
            if (highHeadroomDurationSec >= 5.0) {
                val next = capToDevice(activeTier.stepUp())
                if (next != activeTier) {
                    activeTier = next
                    tierChanged = true
                }
                highHeadroomDurationSec = 0.0
            }
        } else {
            lowPerfDurationSec = (lowPerfDurationSec - windowSec * 0.5).coerceAtLeast(0.0)
        }

        return tierChanged
    }

    fun snapshot(): PerformanceTelemetry = PerformanceTelemetry(
        currentFps = lastReportedFps,
        targetFps = effectiveTargetFps(),
        activeQuality = activeTier,
        frameTimeMs = lastAvgFrameMs,
        deviceMaxRefreshHz = deviceMaxHz,
    )
}
