/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.keyguard.ui.viewmodel

import android.content.Context
import android.util.Log
import android.util.MathUtils
import androidx.compose.runtime.getValue
import androidx.compose.ui.geometry.Offset
import com.android.app.animation.Interpolators
import com.android.systemui.common.ui.domain.interactor.ConfigurationInteractor
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.BurnInInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardTransitionInteractor
import com.android.systemui.keyguard.shared.model.BurnInModel
import com.android.systemui.keyguard.shared.model.BurnInModel.Companion.MAX_LARGE_CLOCK_SCALE
import com.android.systemui.keyguard.shared.model.Edge
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.ui.StateToValue
import com.android.systemui.lifecycle.HydratedActivatable
import com.android.systemui.res.R
import com.android.systemui.scene.shared.flag.SceneContainerFlag
import com.android.systemui.shade.ShadeDisplayAware
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn

/**
 * Models UI state for elements that need to apply anti-burn-in tactics when showing in AOD
 * (always-on display).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@SysUISingleton
class AodBurnInViewModel
@Inject
constructor(
    @Background private val bgScope: CoroutineScope,
    @Application private val applicationScope: CoroutineScope,
    private val burnInInteractor: BurnInInteractor,
    @ShadeDisplayAware private val configurationInteractor: ConfigurationInteractor,
    private val keyguardInteractor: KeyguardInteractor,
    private val keyguardTransitionInteractor: KeyguardTransitionInteractor,
    private val goneToAodTransitionViewModel: GoneToAodTransitionViewModel,
    private val lockscreenToAodTransitionViewModel: LockscreenToAodTransitionViewModel,
    private val aodToLockscreenTransitionViewModel: AodToLockscreenTransitionViewModel,
    private val occludedToLockscreenTransitionViewModel: OccludedToLockscreenTransitionViewModel,
    private val keyguardClockViewModel: KeyguardClockViewModel,
    @ShadeDisplayAware private val context: Context,
) {
    private val TAG = "AodBurnInViewModel"
    private val burnInParams = MutableStateFlow(BurnInParameters())

    fun updateBurnInParams(params: BurnInParameters) {
        burnInParams.value =
            if (SceneContainerFlag.isEnabled) {
                params
            } else {
                val minViewY = params.minViewY()
                val topInset = params.topInset()
                if (minViewY < topInset) {
                    // minViewY should never be below the inset. Correct it if needed
                    Log.w(
                        TAG,
                        "minViewY is below topInset: $params minViewY=$minViewY topInset=$topInset",
                    )
                    params.copy(minViewY = { topInset })
                } else {
                    params
                }
            }
    }

    /** All burn-in movement: x,y,scale, to shift items and prevent burn-in */
    val movement: StateFlow<BurnInModel> =
        burnInParams
            .flatMapLatest { params ->
                configurationInteractor
                    .dimensionPixelSize(
                        setOf(
                            R.dimen.keyguard_enter_from_top_translation_y,
                            R.dimen.keyguard_enter_from_side_translation_x,
                        )
                    )
                    .flatMapLatest { dimens ->
                        combine(
                            keyguardInteractor.keyguardTranslationY.onStart { emit(0f) },
                            burnIn(params),
                            goneToAodTransitionViewModel
                                .enterFromTopTranslationY(
                                    dimens[R.dimen.keyguard_enter_from_top_translation_y]!!
                                )
                                .onStart { emit(StateToValue()) },
                            goneToAodTransitionViewModel
                                .enterFromSideTranslationX(
                                    dimens[R.dimen.keyguard_enter_from_side_translation_x]!!
                                )
                                .onStart { emit(StateToValue()) },
                            lockscreenToAodTransitionViewModel
                                .enterFromSideTranslationX(
                                    dimens[R.dimen.keyguard_enter_from_side_translation_x]!!
                                )
                                .onStart { emit(StateToValue()) },
                            occludedToLockscreenTransitionViewModel.lockscreenTranslationY.onStart {
                                emit(0f)
                            },
                            aodToLockscreenTransitionViewModel
                                .translationX(params.translationX)
                                .onStart { emit(StateToValue()) },
                            aodToLockscreenTransitionViewModel
                                .translationY(params.translationY)
                                .onStart { emit(StateToValue()) },
                        ) { flows ->
                            val keyguardTranslationY = flows[0] as Float
                            val burnInModel = flows[1] as BurnInModel
                            val goneToAodTranslationY = flows[2] as StateToValue
                            val goneToAodTranslationX = flows[3] as StateToValue
                            val lockscreenToAodTranslationX = flows[4] as StateToValue
                            val occludedToLockscreen = flows[5] as Float
                            val aodToLockscreenTranslationX = flows[6] as StateToValue
                            val aodToLockscreenTranslationY = flows[7] as StateToValue

                            val translationY =
                                if (aodToLockscreenTranslationY.transitionState.isTransitioning()) {
                                    aodToLockscreenTranslationY.value ?: 0f
                                } else if (
                                    goneToAodTranslationY.transitionState.isTransitioning()
                                ) {
                                    (goneToAodTranslationY.value ?: 0f) + burnInModel.translationY
                                } else {
                                    burnInModel.translationY +
                                        occludedToLockscreen +
                                        keyguardTranslationY
                                }
                            val translationX =
                                if (aodToLockscreenTranslationX.transitionState.isTransitioning()) {
                                    aodToLockscreenTranslationX.value ?: 0f
                                } else {
                                    burnInModel.translationX +
                                        (goneToAodTranslationX.value ?: 0f) +
                                        (lockscreenToAodTranslationX.value ?: 0f)
                                }
                            burnInModel.copy(
                                translationX = translationX.toInt(),
                                translationY = translationY.toInt(),
                            )
                        }
                    }
            }
            .stateIn(
                scope = if (SceneContainerFlag.isEnabled) bgScope else applicationScope,
                started = SharingStarted.WhileSubscribed(),
                initialValue = BurnInModel(),
            )

    private fun burnIn(params: BurnInParameters): Flow<BurnInModel> {
        return combine(
            merge(
                    keyguardTransitionInteractor.transition(Edge.create(to = KeyguardState.AOD)),
                    keyguardTransitionInteractor
                        .transition(Edge.create(from = KeyguardState.AOD))
                        .map { it.copy(value = 1f - it.value) },
                    keyguardTransitionInteractor
                        .transition(Edge.create(to = KeyguardState.LOCKSCREEN))
                        .filter { it.from != KeyguardState.AOD }
                        .map { it.copy(value = 0f) },
                )
                .onStart {
                    val transitionState = keyguardTransitionInteractor.transitionState.value
                    if (transitionState.isTransitioning(to = KeyguardState.AOD)) {
                        emit(transitionState)
                    } else if (transitionState.isTransitioning(from = KeyguardState.AOD)) {
                        emit(transitionState.copy(value = 1f - transitionState.value))
                    } else {
                        emit(transitionState.copy(value = 0f))
                    }
                }
                .map { Interpolators.FAST_OUT_SLOW_IN.getInterpolation(it.value) },
            burnInSource(params),
        ) { interpolated, burnIn ->
            if (interpolated == 0f) {
                // Out of AOD: the next AOD session sweeps from the laid-out position again.
                sweepStartMs = 0L
            }
            val useAltAod =
                keyguardClockViewModel.currentClock.value
                    ?.config
                    ?.useAlternateSmartspaceAODTransition == true
            // Only scale large non-weather clocks elements in large weather clock will translate
            // the same as smartspace
            val useScaleOnly = (!useAltAod) && keyguardClockViewModel.isLargeClockVisible.value

            val burnInY = MathUtils.lerp(0, burnIn.translationY, interpolated).toInt()
            val translationY = max(params.topInset() - params.minViewY(), burnInY)
            BurnInModel(
                translationX = MathUtils.lerp(0, burnIn.translationX, interpolated).toInt(),
                translationY = translationY,
                scale = MathUtils.lerp(burnIn.scale, MAX_LARGE_CLOCK_SCALE, 1f - interpolated),
                scaleClockOnly = useScaleOnly,
            )
        }
    }
    private var sweepStartMs = 0L

    /**
     * Burn-in movement for AOD. When the device sets an AOD sweep area, use the Motorola-style
     * sweep: on every time tick the AOD content moves [R.dimen.aod_burn_in_sweep_step] px, up to
     * the top of the area, down to the bottom and back, plus a random horizontal step. This keeps
     * the content inside a panel AOD window and spreads wear over the whole area. Otherwise use
     * the default AOSP offsets.
     */
    private fun burnInSource(params: BurnInParameters): Flow<BurnInModel> {
        val res = context.resources
        val areaTop = res.getDimensionPixelSize(R.dimen.aod_burn_in_sweep_top)
        val areaBottom = res.getDimensionPixelSize(R.dimen.aod_burn_in_sweep_bottom)
        val step = res.getDimensionPixelSize(R.dimen.aod_burn_in_sweep_step)
        if (areaBottom <= areaTop || step <= 0) {
            return burnInInteractor.burnIn(
                xDimenResourceId = R.dimen.burn_in_prevention_offset_x,
                yDimenResourceId = R.dimen.burn_in_prevention_offset_y,
            )
        }
        val xStep = res.getDimensionPixelSize(R.dimen.aod_burn_in_sweep_x)
        return keyguardInteractor.dozeTimeTick.map {
            sweep(params, areaTop, areaBottom, step, xStep)
        }
    }

    private fun sweep(
        params: BurnInParameters,
        areaTop: Int,
        areaBottom: Int,
        step: Int,
        xStep: Int,
    ): BurnInModel {
        val now = System.currentTimeMillis()
        if (sweepStartMs == 0L) sweepStartMs = now
        val translationX = intArrayOf(-xStep, 0, xStep).random()
        val contentTop = params.minBurnInViewY()
        val contentBottom = params.maxBurnInViewY()
        if (contentTop == Int.MAX_VALUE || contentBottom <= contentTop) {
            return BurnInModel(translationX = translationX)
        }
        // Offsets that keep the content inside the area: lo moves it to the top, hi to the bottom.
        val lo = areaTop - contentTop
        val hi = areaBottom - contentBottom
        val span = hi - lo
        if (span <= 0) {
            // Taller than the area: centre it and only move horizontally.
            return BurnInModel(translationX = translationX, translationY = (lo + hi) / 2)
        }
        // Start from the laid-out position (clamped into the area), go up to the top, down to
        // the bottom and back: a triangle wave of period 2 * span, step px per minute.
        val start = min(max(0, lo), hi)
        val cycleMs = 2L * span * MILLIS_PER_MINUTE / step
        val moved = ((now - sweepStartMs) % cycleMs) * step / MILLIS_PER_MINUTE
        val phase = (span - (start - lo) + moved) % (2L * span)
        val y = lo + kotlin.math.abs(span - phase).toInt()
        return BurnInModel(translationX = translationX, translationY = y)
    }

    private companion object {
        const val MILLIS_PER_MINUTE = 60_000L
    }
}

class BurnInMovementState
@AssistedInject
constructor(private val aodBurnInViewModel: AodBurnInViewModel) : HydratedActivatable() {
    val translation: Offset by
        aodBurnInViewModel.movement
            .map { Offset(it.translationX.toFloat(), it.translationY.toFloat()) }
            .hydratedStateOf(initialValue = Offset(0f, 0f))

    val scale: BurnInScaleViewModel by
        aodBurnInViewModel.movement
            .map { BurnInScaleViewModel(it.scale, it.scaleClockOnly) }
            .hydratedStateOf(initialValue = BurnInScaleViewModel())

    @AssistedFactory
    interface Factory {
        fun create(): BurnInMovementState
    }
}

/** UI-sourced parameters to pass into the various methods of [AodBurnInViewModel]. */
data class BurnInParameters(
    /** System insets that keyguard needs to stay out of */
    val topInset: () -> Int = { 0 },
    /** The min y-value of the visible elements on lockscreen */
    val minViewY: () -> Int = { Int.MAX_VALUE },
    /** The laid-out top of the content that moves for burn-in on AOD */
    val minBurnInViewY: () -> Int = { Int.MAX_VALUE },
    /** The laid-out bottom of the content that moves for burn-in on AOD */
    val maxBurnInViewY: () -> Int = { Int.MIN_VALUE },
    /** The current y translation of the view */
    val translationY: () -> Float? = { null },
    /** The current x translation of the view */
    val translationX: () -> Float? = { null },
)

/**
 * Models UI state of the scaling to apply to elements that need to be scaled for anti-burn-in
 * purposes.
 */
data class BurnInScaleViewModel(
    val scale: Float = MAX_LARGE_CLOCK_SCALE,
    /** Whether the scale only applies to clock UI elements. */
    val scaleClockOnly: Boolean = false,
)
