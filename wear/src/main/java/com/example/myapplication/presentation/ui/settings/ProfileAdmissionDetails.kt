package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.example.myapplication.R
import com.example.myapplication.agent.profile.BodyWearState
import com.example.myapplication.agent.profile.DeviceGuardState
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.HighPowerGuardAction
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileAdmissionReason
import com.example.myapplication.agent.profile.ThermalPressure
import com.example.myapplication.agent.profile.evaluateHighPowerGuard
import com.example.myapplication.agent.remote.ConsoleService

private const val PROFILE_ADMISSION_HEADER_TAG = "profile-admission-detail-header"

/**
 * The execution-profile page keeps the durable choice and the runtime observation
 * visibly separate. The preview card is read-only: it describes the next task
 * admission and never claims to be the snapshot of an in-flight task.
 */
@Composable
internal fun ExecutionProfileChoicePage(
    item: SettingItem,
    control: SettingControl.Choice,
    onPick: (String) -> Unit,
    onBack: () -> Unit,
) {
    val state = rememberTransformingLazyColumnState()
    val selectedIdx = selectedChoiceIndex(control.options, control.current) { option, current ->
        option.value == current
    }

    SettingsScreenScaffold(
        state = state,
        onBack = onBack,
        rowSpacing = SettingsLayout.DetailRowSpacing,
    ) { motion ->
        item(key = "profile-header") {
            // Keep the page on the shared M3 card language. The scaffold supplies
            // the standard Wear back affordance, so this card only carries context.
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.fillMaxWidth().testTag(PROFILE_ADMISSION_HEADER_TAG),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    CardHeaderRow(
                        iconRes = R.drawable.ic_drawer_settings,
                        title = stringResource(item.titleRes),
                        iconTint = MaterialTheme.colorScheme.primary,
                        titleColor = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleMedium,
                        iconSize = 20.dp,
                    )
                    item.summaryRes?.let { summary ->
                        Text(
                            text = stringResource(summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        item(key = "profile-preview") {
            SettingsRowFrame(index = 1, motion = motion) {
                ProfileAdmissionPreviewCard(
                    presentation = item.profileSnapshotPresentation,
                    selectedProfile = ExecutionProfile.fromStorage(control.current),
                )
            }
        }
        item(key = "device-guard") {
            SettingsRowFrame(index = 2, motion = motion) {
                DeviceGuardCard(guardState = ConsoleService.guardState.collectAsState().value)
            }
        }
        choiceRows(
            options = control.options,
            selectedIndex = selectedIdx,
            motion = motion,
            keyOf = { it.value },
            labelOf = { optionLabel(it) },
            enabled = item.enabled,
            firstFrameIndex = 3,
            useRadioButton = true,
            onPick = { option -> onPick(option.value) },
        )
    }
}

@Composable
private fun ProfileAdmissionPreviewCard(
    presentation: ProfileSnapshotPresentation?,
    selectedProfile: ExecutionProfile,
) {
    val profileName = (presentation?.profile ?: selectedProfile).let { profileLabel(it) }
    val scopeHint = stringResource(R.string.profile_admission_scope_hint)

    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CardHeaderRow(
                iconRes = R.drawable.ic_m3_shield_24,
                title = stringResource(R.string.profile_admission_next_task_preview),
                iconTint = MaterialTheme.colorScheme.primary,
                titleColor = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
            Text(
                text = profileName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (presentation == null) {
                Text(
                    text = stringResource(R.string.profile_admission_no_observation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val unknown = presentation.admissionReason == ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN
                val status = if (unknown) {
                    stringResource(R.string.profile_admission_status_unknown)
                } else {
                    admissionModeLabel(presentation.admissionMode)
                }
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_admission_status),
                    value = status,
                    valueColor = admissionStatusColor(presentation.admissionMode, unknown),
                )
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_admission_reason),
                    value = admissionReasonLabel(presentation.admissionReason),
                )
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_admission_model_budget),
                    value = presentation.maxModelAttempts.toString(),
                )
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_admission_tool_budget),
                    value = presentation.maxToolAttempts.toString(),
                )
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_admission_parallel_tools),
                    value = presentation.maxParallelTools.toString(),
                )
                if (!presentation.frontierMechanismsEnabled) {
                    Text(
                        text = stringResource(R.string.profile_admission_frontier_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = scopeHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun DeviceGuardCard(guardState: DeviceGuardState?) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CardHeaderRow(
                iconRes = R.drawable.ic_m3_thermostat_24,
                title = stringResource(R.string.profile_guard_title),
                iconTint = MaterialTheme.colorScheme.primary,
                titleColor = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
                iconSize = 18.dp,
            )
            if (guardState == null) {
                Text(
                    text = stringResource(R.string.profile_guard_monitor_inactive),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val decision = evaluateHighPowerGuard(guardState)
                val thermalColor = when (guardState.thermalPressure) {
                    ThermalPressure.SEVERE,
                    ThermalPressure.CRITICAL -> MaterialTheme.colorScheme.error
                    ThermalPressure.NORMAL -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val policyColor = when (decision.action) {
                    HighPowerGuardAction.ALLOW -> MaterialTheme.colorScheme.primary
                    HighPowerGuardAction.PAUSE_THERMAL,
                    HighPowerGuardAction.DENY_ON_BODY -> MaterialTheme.colorScheme.error
                    HighPowerGuardAction.REQUIRE_MANUAL_CONFIRM -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_guard_wear_label),
                    value = guardWearLabel(guardState.wearState),
                    valueColor = when (guardState.wearState) {
                        BodyWearState.OFF_BODY -> MaterialTheme.colorScheme.primary
                        BodyWearState.ON_BODY -> MaterialTheme.colorScheme.onSurface
                        BodyWearState.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_guard_thermal_label),
                    value = guardThermalLabel(guardState.thermalPressure),
                    valueColor = thermalColor,
                )
                ProfileAdmissionPreviewValueRow(
                    title = stringResource(R.string.profile_guard_policy_label),
                    value = guardPolicyLabel(decision.action),
                    valueColor = policyColor,
                )
            }
        }
    }
}

@Composable
private fun guardWearLabel(state: BodyWearState): String = stringResource(
    when (state) {
        BodyWearState.ON_BODY -> R.string.profile_guard_wear_on_body
        BodyWearState.OFF_BODY -> R.string.profile_guard_wear_off_body
        BodyWearState.UNKNOWN -> R.string.profile_guard_wear_unknown
    },
)

@Composable
private fun guardThermalLabel(pressure: ThermalPressure): String = stringResource(
    when (pressure) {
        ThermalPressure.NORMAL -> R.string.profile_guard_thermal_normal
        ThermalPressure.MODERATE -> R.string.profile_guard_thermal_moderate
        ThermalPressure.SEVERE -> R.string.profile_guard_thermal_severe
        ThermalPressure.CRITICAL -> R.string.profile_guard_thermal_critical
        ThermalPressure.UNKNOWN -> R.string.profile_guard_thermal_unknown
    },
)

@Composable
private fun guardPolicyLabel(action: HighPowerGuardAction): String = stringResource(
    when (action) {
        HighPowerGuardAction.ALLOW -> R.string.profile_guard_policy_allow
        HighPowerGuardAction.DENY_ON_BODY -> R.string.profile_guard_policy_deny_on_body
        HighPowerGuardAction.REQUIRE_MANUAL_CONFIRM -> R.string.profile_guard_policy_manual_confirm
        HighPowerGuardAction.PAUSE_THERMAL -> R.string.profile_guard_policy_pause_thermal
    },
)

/** Plain label/value rows keep the preview card legible on a small round display. */
@Composable
private fun ProfileAdmissionPreviewValueRow(
    title: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = valueColor,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun profileLabel(profile: ExecutionProfile): String = stringResource(
    when (profile) {
        ExecutionProfile.LITE -> R.string.settings_execution_profile_lite
        ExecutionProfile.BALANCED -> R.string.settings_execution_profile_balanced
        ExecutionProfile.HIGH -> R.string.settings_execution_profile_high
        ExecutionProfile.ULTRA -> R.string.settings_execution_profile_ultra
        ExecutionProfile.LAB -> R.string.settings_execution_profile_lab
        ExecutionProfile.FRONTIER -> R.string.settings_execution_profile_frontier
    },
)

@Composable
private fun admissionModeLabel(mode: ProfileAdmissionMode): String = stringResource(
    when (mode) {
        ProfileAdmissionMode.READY -> R.string.profile_admission_ready
        ProfileAdmissionMode.SERIALIZED -> R.string.profile_admission_serialized
        ProfileAdmissionMode.PAUSED -> R.string.profile_admission_paused
        ProfileAdmissionMode.BLOCKED -> R.string.profile_admission_blocked
    },
)

@Composable
private fun admissionReasonLabel(reason: ProfileAdmissionReason): String = stringResource(
    when (reason) {
        ProfileAdmissionReason.NONE -> R.string.profile_admission_reason_none
        ProfileAdmissionReason.LOW_MEMORY -> R.string.profile_admission_reason_low_memory
        ProfileAdmissionReason.INSUFFICIENT_MEMORY -> R.string.profile_admission_reason_insufficient_memory
        ProfileAdmissionReason.INSUFFICIENT_STORAGE -> R.string.profile_admission_reason_insufficient_storage
        ProfileAdmissionReason.THERMAL_PROTECTION -> R.string.profile_admission_reason_thermal
        ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN -> R.string.profile_admission_reason_unknown
        ProfileAdmissionReason.NOT_CHARGING -> R.string.profile_admission_reason_not_charging
        ProfileAdmissionReason.FOREGROUND_CONTENTION -> R.string.profile_admission_reason_foreground_contention
        ProfileAdmissionReason.CANCELLED -> R.string.profile_admission_reason_cancelled
    },
)

@Composable
private fun admissionStatusColor(
    mode: ProfileAdmissionMode,
    unknown: Boolean,
) = when {
    unknown -> MaterialTheme.colorScheme.onSurfaceVariant
    mode == ProfileAdmissionMode.BLOCKED -> MaterialTheme.colorScheme.error
    mode == ProfileAdmissionMode.READY -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
