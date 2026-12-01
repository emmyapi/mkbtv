@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.tv.material3.Button
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.repository.SegmentKind
import com.nuvio.tv.ui.theme.NuvioTheme
import java.util.Locale

@Composable
internal fun SegmentEditorDialog(
    draft: SegmentDraft,
    onChange: (SegmentKind, Long, Long) -> Unit,
    onSend: (String, Boolean) -> Unit,
    onClose: () -> Unit
) {
    val end = draft.endMs ?: return
    var key by remember { mutableStateOf("") }
    var editingKey by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val close = remember { FocusRequester() }
    val editable = !draft.sending && !draft.received
    Dialog(onDismissRequest = onClose, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.width(500.dp).background(NuvioTheme.colors.Modal, RoundedCornerShape(16.dp))
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.segment_mark), color = NuvioTheme.colors.TextPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (kind in SegmentKind.entries) {
                    val label = when (kind) {
                        SegmentKind.RECAP -> R.string.segment_recap
                        SegmentKind.INTRO -> R.string.segment_intro
                        SegmentKind.CREDITS -> R.string.segment_credits
                    }
                    Button(onClick = { onChange(kind, draft.startMs, end) }, enabled = editable,
                        modifier = if (kind == SegmentKind.INTRO) Modifier.focusRequester(first) else Modifier) {
                        Text((if (kind == draft.kind) "✓ " else "") + stringResource(label))
                    }
                }
            }
            SegmentTimeRow(R.string.segment_start, draft.startMs, editable) { onChange(draft.kind, it, end) }
            SegmentTimeRow(R.string.segment_end, end, editable) { onChange(draft.kind, draft.startMs, it) }
            if (editable && (editingKey || draft.status == SegmentStatus.KEY_REQUIRED || draft.status == SegmentStatus.KEY_REJECTED)) {
                Text(stringResource(R.string.segment_key_hint), color = NuvioTheme.colors.TextSecondary)
                OutlinedTextField(value = key, onValueChange = { key = it.take(512) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    label = { Text(stringResource(R.string.segment_key), color = NuvioTheme.colors.TextSecondary) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = NuvioTheme.colors.TextPrimary,
                        unfocusedTextColor = NuvioTheme.colors.TextPrimary,
                        focusedBorderColor = NuvioTheme.colors.FocusRing,
                        unfocusedBorderColor = NuvioTheme.colors.Border,
                        cursorColor = NuvioTheme.colors.FocusRing
                    ))
            } else if (editable) {
                Button(onClick = { editingKey = true }) { Text(stringResource(R.string.segment_key)) }
            }
            val notice = when (draft.status) {
                SegmentStatus.SENT -> R.string.segment_sent
                SegmentStatus.SENT_KEY_UNSAVED -> R.string.segment_sent_key_unsaved
                SegmentStatus.LOCKED -> R.string.segment_locked
                SegmentStatus.REJECTED -> R.string.segment_rejected
                SegmentStatus.KEY_REQUIRED -> R.string.segment_key_required
                SegmentStatus.KEY_REJECTED -> R.string.segment_key_rejected
                SegmentStatus.INVALID -> R.string.segment_invalid
                SegmentStatus.CONFLICT -> R.string.segment_conflict
                SegmentStatus.RATE_LIMIT -> R.string.segment_rate_limit
                SegmentStatus.UNCERTAIN -> R.string.segment_uncertain
                SegmentStatus.KEY_STORAGE -> R.string.segment_key_storage
                null -> null
            }
            if (notice != null) Text(stringResource(notice), color = NuvioTheme.colors.TextPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onClose, modifier = Modifier.focusRequester(close)) {
                    Text(stringResource(if (draft.received) R.string.segment_close else R.string.segment_cancel))
                }
                if (!draft.received) {
                    Button(onClick = { onSend(key, draft.status == SegmentStatus.UNCERTAIN) }, enabled = !draft.sending) {
                        Text(stringResource(when {
                            draft.sending -> R.string.segment_sending
                            draft.status == SegmentStatus.UNCERTAIN -> R.string.segment_retry
                            else -> R.string.segment_send
                        }))
                    }
                }
            }
        }
        LaunchedEffect(Unit) { first.requestFocus() }
        LaunchedEffect(draft.status) {
            if (draft.received) key = ""
            if (draft.received || draft.status == SegmentStatus.UNCERTAIN) close.requestFocus()
        }
    }
}

@Composable
private fun SegmentTimeRow(label: Int, time: Long, enabled: Boolean, change: (Long) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label) + "  " + String.format(Locale.ROOT, "%d:%02d:%02d.%03d",
            time / 3_600_000, time / 60_000 % 60, time / 1_000 % 60, time % 1_000), Modifier.weight(1f), color = NuvioTheme.colors.TextPrimary)
        Button(onClick = { change(time - 100) }, enabled = enabled) { Text("−0.1 s") }
        Button(onClick = { change(time + 100) }, enabled = enabled) { Text("+0.1 s") }
    }
}
