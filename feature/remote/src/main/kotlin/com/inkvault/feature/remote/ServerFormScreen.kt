@file:Suppress("TooManyFunctions")

package com.inkvault.feature.remote

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.AbsxSignalKind
import com.inkvault.core.ui.Ink
import com.inkvault.remote.sync.ConnectionResult
import com.inkvault.remote.sync.RemoteKind

private const val FTP_PORT_DEFAULT = "21"

/**
 * Add-and-edit form styled with Ink Editorial OLED v2: flat tonal panels, `1dp` hairlines,
 * guaranteed `>= 48dp` toggle rows, SMB guest login toggle, and default SMB 3.1.1 encryption note.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerFormScreen(
    viewModel: ServerFormViewModel = hiltViewModel(),
    onDone: () -> Unit = {},
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()

    if (status.saved) {
        LaunchedEffect(Unit) { onDone() }
    }

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val canvasColor = if (isDark) Ink.Black else MaterialTheme.colorScheme.background
    val topBarColor = if (isDark) Ink.ScrimSolid else MaterialTheme.colorScheme.surface
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

    Scaffold(
        containerColor = canvasColor,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = topBarColor,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                    title = { Text(stringResource(R.string.remote_add_server)) },
                )
                HorizontalDivider(thickness = 1.dp, color = hairlineColor)
            }
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .background(canvasColor)
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            KindPicker(
                kind = form.kind,
                enabled = form.serverId == null,
                onKind = { viewModel.update(form.copy(kind = it)) },
            )
            FormFields(form = form, status = status, isDark = isDark, onUpdate = viewModel::update)
            TestButton(testing = status.testing, onTest = viewModel::testConnection)
            status.testResult?.let { TestResultLine(result = it) }
            if (status.saveBlocked) {
                Text(
                    text = status.saveError ?: stringResource(R.string.remote_invalid_details),
                    color = Ink.Alarm,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val saveLabel = stringResource(R.string.remote_save)
            Button(
                onClick = viewModel::save,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .semantics { contentDescription = saveLabel },
            ) {
                Text(saveLabel)
            }
        }
    }
}

@Composable
private fun FormFields(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    when (form.kind) {
        RemoteKind.SMB -> SmbFields(form, status, isDark, onUpdate)
        RemoteKind.FTP -> FtpFields(form, status, onUpdate)
        RemoteKind.WEBDAV, RemoteKind.OPDS -> WebDavOpdsFields(form, status, onUpdate)
        RemoteKind.KOMGA, RemoteKind.KAVITA -> SyncFields(form, status, onUpdate)
    }
}

@Composable
private fun SmbFields(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    val hint = stringResource(R.string.remote_field_label_hint)
    FormField(R.string.remote_field_label, form.label, ServerFormViewModel.FIELD_LABEL, status, placeholder = hint) {
        onUpdate(form.copy(label = it))
    }
    FormField(R.string.remote_field_host, form.host, ServerFormViewModel.FIELD_HOST, status) {
        onUpdate(form.copy(host = it))
    }
    FormField(R.string.remote_field_share_optional, form.share, ServerFormViewModel.FIELD_SHARE, status) {
        onUpdate(form.copy(share = it))
    }
    FormField(R.string.remote_field_path_optional, form.path, ServerFormViewModel.FIELD_PATH, status) {
        onUpdate(form.copy(path = it))
    }
    CheckRow(R.string.remote_guest_login, form.isGuest) { onUpdate(form.copy(isGuest = it)) }
    if (!form.isGuest) {
        FormField(R.string.remote_field_username, form.username, ServerFormViewModel.FIELD_USERNAME, status) {
            onUpdate(form.copy(username = it))
        }
        FormField(
            R.string.remote_field_password,
            form.password,
            ServerFormViewModel.FIELD_PASSWORD,
            status,
            secret = true,
        ) { onUpdate(form.copy(password = it)) }
    }
    CheckRow(R.string.remote_allow_unsigned, form.allowUnsigned) { onUpdate(form.copy(allowUnsigned = it)) }
    Surface(
        color = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            AbsxSignalDot(
                kind = if (form.allowUnsigned) AbsxSignalKind.WARNING else AbsxSignalKind.ONLINE,
                modifier = Modifier.padding(top = 5.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.remote_smb_security_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FtpFields(
    form: ServerForm,
    status: ServerFormStatus,
    onUpdate: (ServerForm) -> Unit,
) {
    FormField(
        R.string.remote_field_label,
        form.label,
        ServerFormViewModel.FIELD_LABEL,
        status,
        placeholder = stringResource(R.string.remote_field_label_hint),
    ) {
        onUpdate(form.copy(label = it))
    }
    FormField(R.string.remote_field_host, form.host, ServerFormViewModel.FIELD_HOST, status) {
        onUpdate(form.copy(host = it))
    }
    FormField(
        R.string.remote_field_port,
        form.port,
        ServerFormViewModel.FIELD_PORT,
        status,
        placeholder = FTP_PORT_DEFAULT,
        keyboardType = KeyboardType.Number,
    ) {
        onUpdate(form.copy(port = it))
    }
    FormField(R.string.remote_field_path, form.path, ServerFormViewModel.FIELD_PATH, status) {
        onUpdate(form.copy(path = it))
    }
    FormField(R.string.remote_field_username, form.username, ServerFormViewModel.FIELD_USERNAME, status) {
        onUpdate(form.copy(username = it))
    }
    FormField(
        R.string.remote_field_password,
        form.password,
        ServerFormViewModel.FIELD_PASSWORD,
        status,
        secret = true,
    ) {
        onUpdate(form.copy(password = it))
    }
    CheckRow(R.string.remote_use_tls, form.useTls) {
        onUpdate(form.copy(useTls = it))
    }
    CheckRow(R.string.remote_allow_cleartext, form.allowCleartext) {
        onUpdate(form.copy(allowCleartext = it))
    }
}

@Composable
private fun WebDavOpdsFields(
    form: ServerForm,
    status: ServerFormStatus,
    onUpdate: (ServerForm) -> Unit,
) {
    FormField(
        R.string.remote_field_label,
        form.label,
        ServerFormViewModel.FIELD_LABEL,
        status,
        placeholder = stringResource(R.string.remote_field_label_hint),
    ) {
        onUpdate(form.copy(label = it))
    }
    FormField(
        R.string.remote_field_base_url,
        form.baseUrl,
        ServerFormViewModel.FIELD_BASE_URL,
        status,
        keyboardType = KeyboardType.Uri,
    ) {
        onUpdate(form.copy(baseUrl = it))
    }
    FormField(R.string.remote_field_username, form.username, ServerFormViewModel.FIELD_USERNAME, status) {
        onUpdate(form.copy(username = it))
    }
    FormField(
        R.string.remote_field_password,
        form.password,
        ServerFormViewModel.FIELD_PASSWORD,
        status,
        secret = true,
    ) {
        onUpdate(form.copy(password = it))
    }
    CheckRow(R.string.remote_allow_cleartext, form.allowCleartext) {
        onUpdate(form.copy(allowCleartext = it))
    }
}

@Composable
private fun SyncFields(
    form: ServerForm,
    status: ServerFormStatus,
    onUpdate: (ServerForm) -> Unit,
) {
    FormField(
        R.string.remote_field_base_url,
        form.baseUrl,
        ServerFormViewModel.FIELD_BASE_URL,
        status,
        keyboardType = KeyboardType.Uri,
    ) {
        onUpdate(form.copy(baseUrl = it))
    }
    CheckRow(R.string.remote_use_api_key, form.useApiKey) {
        onUpdate(form.copy(useApiKey = it))
    }
    if (form.useApiKey) {
        FormField(
            R.string.remote_field_api_key,
            form.apiKey,
            ServerFormViewModel.FIELD_API_KEY,
            status,
            secret = true,
        ) {
            onUpdate(form.copy(apiKey = it))
        }
    } else {
        FormField(R.string.remote_field_username, form.username, ServerFormViewModel.FIELD_USERNAME, status) {
            onUpdate(form.copy(username = it))
        }
        FormField(
            R.string.remote_field_password,
            form.password,
            ServerFormViewModel.FIELD_PASSWORD,
            status,
            secret = true,
        ) {
            onUpdate(form.copy(password = it))
        }
    }
    CheckRow(R.string.remote_allow_cleartext, form.allowCleartext) {
        onUpdate(form.copy(allowCleartext = it))
    }
}

@Composable
private fun KindPicker(kind: RemoteKind, enabled: Boolean, onKind: (RemoteKind) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (value in selectableKinds(kind)) {
            KindChip(value, kindLabelRes(value), kind, enabled, onKind)
        }
    }
}

@Composable
private fun KindChip(
    value: RemoteKind,
    labelRes: Int,
    selected: RemoteKind,
    enabled: Boolean,
    onKind: (RemoteKind) -> Unit,
) {
    FilterChip(
        selected = selected == value,
        enabled = enabled,
        onClick = { onKind(value) },
        modifier = Modifier.heightIn(min = 48.dp),
        label = { Text(stringResource(labelRes)) },
    )
}

@Composable
private fun FormField(
    labelRes: Int,
    value: String,
    field: String,
    status: ServerFormStatus,
    placeholder: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    secret: Boolean = false,
    onValue: (String) -> Unit,
) {
    val invalid = status.invalidFields.contains(field)
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        label = { Text(stringResource(labelRes)) },
        placeholder = placeholder?.let { { Text(it) } },
        isError = invalid,
        supportingText = if (invalid) {
            { Text(stringResource(R.string.remote_invalid_field)) }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CheckRow(labelRes: Int, checked: Boolean, onChecked: (Boolean) -> Unit) {
    val label = stringResource(labelRes)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = onChecked,
            )
            .padding(horizontal = 4.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun TestButton(testing: Boolean, onTest: () -> Unit) {
    val label = stringResource(R.string.remote_test_connection)
    TextButton(
        onClick = onTest,
        enabled = !testing,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .semantics { contentDescription = label },
    ) {
        if (testing) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(20.dp)
                    .semantics { contentDescription = label },
                strokeWidth = 2.dp,
            )
        } else {
            Text(label)
        }
    }
}

@Composable
private fun TestResultLine(result: ConnectionResult) {
    val text = when (result) {
        ConnectionResult.Ok -> stringResource(R.string.remote_result_ok)
        ConnectionResult.AuthFailed -> stringResource(R.string.remote_result_auth_failed)
        ConnectionResult.Unreachable -> stringResource(R.string.remote_result_unreachable)
        ConnectionResult.SecurityRefused -> stringResource(R.string.remote_result_security_refused)
        ConnectionResult.NotFound -> stringResource(R.string.remote_result_not_found)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (result == ConnectionResult.Ok) Ink.SignalOnline else Ink.Alarm,
    )
}
