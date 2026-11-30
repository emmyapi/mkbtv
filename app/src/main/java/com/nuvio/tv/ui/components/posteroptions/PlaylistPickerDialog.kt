package com.nuvio.tv.ui.components.posteroptions

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.tracking.LOCAL_LIBRARY_LIST_KEY
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.domain.model.localizedTitle
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.collection.NuvioTextField
import com.nuvio.tv.ui.theme.NuvioTheme

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PlaylistPickerHost(picker: LibraryPlaylistPicker) {
    val current by picker.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(picker, context) {
        picker.errors.collect { error ->
            val message = error.localizedMessage ?: context.getString(R.string.library_picker_error)
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    val draft = current ?: return
    val error = draft.error?.let { it.localizedMessage ?: stringResource(R.string.library_picker_error) }

    when {
        !draft.loaded -> NuvioDialog(
            onDismiss = picker::dismiss,
            title = draft.input.title,
            subtitle = error ?: stringResource(R.string.library_picker_loading)
        ) {
            if (error != null) {
                Button(onClick = picker::load) { Text(stringResource(R.string.action_retry)) }
            }
        }

        draft.creating -> {
            var name by rememberSaveable { mutableStateOf("") }
            val nameFocus = remember { FocusRequester() }
            NuvioDialog(
                onDismiss = { if (draft.submittingName) picker.dismiss() else picker.setCreating(false) },
                title = stringResource(R.string.library_picker_create)
            ) {
                NuvioTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.library_picker_name),
                    focusRequester = nameFocus,
                    modifier = Modifier.fillMaxWidth()
                )
                if (error != null) Text(error, color = NuvioTheme.colors.TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { picker.create(name) }, enabled = name.isNotBlank() && !draft.submittingName) {
                        Text(stringResource(R.string.library_list_create))
                    }
                    Button(onClick = { picker.setCreating(false) }, enabled = !draft.submittingName) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
                LaunchedEffect(Unit) { nameFocus.requestFocus() }
            }
        }

        else -> PosterListPickerDialog(
            title = draft.input.title,
            tabs = draft.tabs,
            membership = draft.membership,
            error = error,
            onToggle = picker::toggle,
            onDismiss = picker::dismiss,
            onCreate = { picker.setCreating(true) }
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PosterListPickerDialog(
    title: String,
    tabs: List<LibraryListTab>,
    membership: Map<String, Boolean>,
    error: String?,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
    onCreate: () -> Unit
) {
    val watchLaterFocus = remember { FocusRequester() }
    var requestedFocus by remember { mutableStateOf(false) }
    NuvioDialog(
        onDismiss = onDismiss,
        title = title,
        width = 500.dp
    ) {
        if (error != null) Text(error, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextPrimary)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 260.dp),
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(tabs, key = { it.key }) { tab ->
                val selected = membership[tab.key] == true
                val isWatchLater = tab.key == LOCAL_LIBRARY_LIST_KEY
                val focus = if (isWatchLater) Modifier.focusRequester(watchLaterFocus) else Modifier
                Button(
                    onClick = { onToggle(tab.key) },
                    modifier = focus.fillMaxWidth().semantics {
                        role = Role.Checkbox
                        toggleableState = if (selected) ToggleableState.On else ToggleableState.Off
                    },
                    scale = ButtonDefaults.scale(focusedScale = 1f),
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundCard,
                        contentColor = NuvioTheme.colors.TextPrimary
                    )
                ) {
                    Icon(
                        imageVector = if (selected) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                        contentDescription = null
                    )
                    Text(
                        text = tab.localizedTitle(),
                        modifier = Modifier.weight(1f).padding(start = 12.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (isWatchLater && !requestedFocus) {
                    LaunchedEffect(Unit) {
                        watchLaterFocus.requestFocus()
                        requestedFocus = true
                    }
                }
            }
        }
        Button(onClick = onCreate) { Text(stringResource(R.string.library_picker_create)) }
    }
}
