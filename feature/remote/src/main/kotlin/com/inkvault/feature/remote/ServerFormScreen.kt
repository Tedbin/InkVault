@file:Suppress("TooManyFunctions")

package com.inkvault.feature.remote

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
private val OledFieldBorder = Color(0xFF3E4451)
private val OledFieldLabel = Color(0xFFB4B9C4)
private val OledFieldPlaceholder = Color(0xFF8E929C)
private val OledUnchecked = Color(0xFF969AA4)

/**
 * Add-and-edit form styled with Ink Editorial OLED v2 (#48):
 * - TopAppBar back navigation arrow
 * - High-contrast OLED input, chip, checkbox, and button tokens (>= 4.5:1 on #000000)
 * - Wrapping FlowRow protocol picker (zero right-edge clipping)
 * - Grouped tonal cards (Connection / Credentials / collapsible Advanced)
 * - Persistent bottom action bar pinning Test Connection & Save above the fold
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
    val titleRes = if (form.serverId == null) R.string.remote_add_server else R.string.remote_edit
    val backLabel = stringResource(R.string.remote_browse_up)

    Scaffold(
        containerColor = canvasColor,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = topBarColor,
                        titleContentColor = if (isDark) Ink.Paper else MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = if (isDark) Ink.Paper else MaterialTheme.colorScheme.onBackground,
                    ),
                    navigationIcon = {
                        IconButton(
                            onClick = onDone,
                            modifier = Modifier.semantics { contentDescription = backLabel },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        }
                    },
                    title = { Text(stringResource(titleRes)) },
                )
                HorizontalDivider(thickness = 1.dp, color = hairlineColor)
            }
        },
        bottomBar = {
            FormActionBar(
                status = status,
                isDark = isDark,
                topBarColor = topBarColor,
                hairlineColor = hairlineColor,
                onTest = viewModel::testConnection,
                onSave = viewModel::save,
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .background(canvasColor)
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            FormSectionCard(
                title = stringResource(R.string.remote_section_connection),
                isDark = isDark,
            ) {
                KindPicker(
                    kind = form.kind,
                    enabled = form.serverId == null,
                    isDark = isDark,
                    onKind = { viewModel.update(form.copy(kind = it)) },
                )
                ConnectionFields(form = form, status = status, isDark = isDark, onUpdate = viewModel::update)
            }

            FormSectionCard(
                title = stringResource(R.string.remote_section_credentials),
                isDark = isDark,
            ) {
                CredentialFields(form = form, status = status, isDark = isDark, onUpdate = viewModel::update)
            }

            AdvancedSectionCard(
                form = form,
                status = status,
                isDark = isDark,
                onUpdate = viewModel::update,
            )
        }
    }
}

@Composable
private fun FormSectionCard(
    title: String,
    isDark: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val panelColor = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainerLow
    val borderColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant
    Surface(
        color = panelColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (isDark) Ink.Paper else MaterialTheme.colorScheme.onSurface,
            )
            content()
        }
    }
}

@Composable
private fun ConnectionFields(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    val labelHint = stringResource(R.string.remote_field_label_hint)
    if (form.kind != RemoteKind.KOMGA && form.kind != RemoteKind.KAVITA) {
        FormField(
            labelRes = R.string.remote_field_label,
            value = form.label,
            field = ServerFormViewModel.FIELD_LABEL,
            status = status,
            isDark = isDark,
            placeholder = labelHint,
        ) { onUpdate(form.copy(label = it)) }
    }
    when (form.kind) {
        RemoteKind.SMB -> {
            FormField(
                labelRes = R.string.remote_field_host,
                value = form.host,
                field = ServerFormViewModel.FIELD_HOST,
                status = status,
                isDark = isDark,
            ) { onUpdate(form.copy(host = it)) }
        }
        RemoteKind.FTP -> {
            FormField(
                labelRes = R.string.remote_field_host,
                value = form.host,
                field = ServerFormViewModel.FIELD_HOST,
                status = status,
                isDark = isDark,
            ) { onUpdate(form.copy(host = it)) }
            FormField(
                labelRes = R.string.remote_field_port,
                value = form.port,
                field = ServerFormViewModel.FIELD_PORT,
                status = status,
                isDark = isDark,
                placeholder = FTP_PORT_DEFAULT,
                keyboardType = KeyboardType.Number,
            ) { onUpdate(form.copy(port = it)) }
        }
        RemoteKind.WEBDAV, RemoteKind.OPDS, RemoteKind.KOMGA, RemoteKind.KAVITA -> {
            FormField(
                labelRes = R.string.remote_field_base_url,
                value = form.baseUrl,
                field = ServerFormViewModel.FIELD_BASE_URL,
                status = status,
                isDark = isDark,
                keyboardType = KeyboardType.Uri,
            ) { onUpdate(form.copy(baseUrl = it)) }
        }
    }
}

@Composable
private fun CredentialFields(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    when (form.kind) {
        RemoteKind.SMB -> {
            CheckRow(R.string.remote_guest_login, form.isGuest, isDark) {
                onUpdate(form.copy(isGuest = it))
            }
            if (!form.isGuest) {
                UsernamePasswordFields(form, status, isDark, onUpdate)
            }
        }
        RemoteKind.KOMGA, RemoteKind.KAVITA -> {
            CheckRow(R.string.remote_use_api_key, form.useApiKey, isDark) {
                onUpdate(form.copy(useApiKey = it))
            }
            if (form.useApiKey) {
                FormField(
                    labelRes = R.string.remote_field_api_key,
                    value = form.apiKey,
                    field = ServerFormViewModel.FIELD_API_KEY,
                    status = status,
                    isDark = isDark,
                    secret = true,
                ) { onUpdate(form.copy(apiKey = it)) }
            } else {
                UsernamePasswordFields(form, status, isDark, onUpdate)
            }
        }
        RemoteKind.FTP, RemoteKind.WEBDAV, RemoteKind.OPDS -> {
            UsernamePasswordFields(form, status, isDark, onUpdate)
        }
    }
}

@Composable
private fun UsernamePasswordFields(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    FormField(
        labelRes = R.string.remote_field_username,
        value = form.username,
        field = ServerFormViewModel.FIELD_USERNAME,
        status = status,
        isDark = isDark,
    ) { onUpdate(form.copy(username = it)) }
    FormField(
        labelRes = R.string.remote_field_password,
        value = form.password,
        field = ServerFormViewModel.FIELD_PASSWORD,
        status = status,
        isDark = isDark,
        secret = true,
    ) { onUpdate(form.copy(password = it)) }
}

@Composable
private fun AdvancedSectionCard(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    val hasAdvancedValue = form.share.isNotBlank() ||
        form.path.isNotBlank() ||
        form.allowUnsigned ||
        form.allowCleartext ||
        !form.useTls ||
        ServerFormViewModel.FIELD_SHARE in status.invalidFields ||
        ServerFormViewModel.FIELD_PATH in status.invalidFields
    var expanded by rememberSaveable(form.kind) { mutableStateOf(hasAdvancedValue) }
    LaunchedEffect(hasAdvancedValue) {
        if (hasAdvancedValue) expanded = true
    }

    val panelColor = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainerLow
    val borderColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant
    val titleColor = if (isDark) Ink.Paper else MaterialTheme.colorScheme.onSurface

    Surface(
        color = panelColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.remote_section_advanced),
                    style = MaterialTheme.typography.titleSmall,
                    color = titleColor,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = if (isDark) OledFieldLabel else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AdvancedFields(form = form, status = status, isDark = isDark, onUpdate = onUpdate)
                }
            }
        }
    }
}

@Composable
private fun AdvancedFields(
    form: ServerForm,
    status: ServerFormStatus,
    isDark: Boolean,
    onUpdate: (ServerForm) -> Unit,
) {
    when (form.kind) {
        RemoteKind.SMB -> {
            FormField(
                labelRes = R.string.remote_field_share_optional,
                value = form.share,
                field = ServerFormViewModel.FIELD_SHARE,
                status = status,
                isDark = isDark,
            ) { onUpdate(form.copy(share = it)) }
            FormField(
                labelRes = R.string.remote_field_path_optional,
                value = form.path,
                field = ServerFormViewModel.FIELD_PATH,
                status = status,
                isDark = isDark,
            ) { onUpdate(form.copy(path = it)) }
            CheckRow(R.string.remote_allow_unsigned, form.allowUnsigned, isDark) {
                onUpdate(form.copy(allowUnsigned = it))
            }
            SmbSecurityBanner(allowUnsigned = form.allowUnsigned, isDark = isDark)
        }
        RemoteKind.FTP -> {
            FormField(
                labelRes = R.string.remote_field_path,
                value = form.path,
                field = ServerFormViewModel.FIELD_PATH,
                status = status,
                isDark = isDark,
            ) { onUpdate(form.copy(path = it)) }
            CheckRow(R.string.remote_use_tls, form.useTls, isDark) {
                onUpdate(form.copy(useTls = it))
            }
            CheckRow(R.string.remote_allow_cleartext, form.allowCleartext, isDark) {
                onUpdate(form.copy(allowCleartext = it))
            }
        }
        RemoteKind.WEBDAV, RemoteKind.OPDS, RemoteKind.KOMGA, RemoteKind.KAVITA -> {
            CheckRow(R.string.remote_allow_cleartext, form.allowCleartext, isDark) {
                onUpdate(form.copy(allowCleartext = it))
            }
        }
    }
}

@Composable
private fun SmbSecurityBanner(allowUnsigned: Boolean, isDark: Boolean) {
    Surface(
        color = if (isDark) Ink.PanelHigh else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            AbsxSignalDot(
                kind = if (allowUnsigned) AbsxSignalKind.WARNING else AbsxSignalKind.ONLINE,
                modifier = Modifier.padding(top = 5.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.remote_smb_security_note),
                style = MaterialTheme.typography.bodySmall,
                color = if (isDark) OledFieldLabel else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KindPicker(
    kind: RemoteKind,
    enabled: Boolean,
    isDark: Boolean,
    onKind: (RemoteKind) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (value in selectableKinds(kind)) {
            KindChip(value, kindLabelRes(value), kind, enabled, isDark, onKind)
        }
    }
}

@Composable
private fun KindChip(
    value: RemoteKind,
    labelRes: Int,
    selected: RemoteKind,
    enabled: Boolean,
    isDark: Boolean,
    onKind: (RemoteKind) -> Unit,
) {
    val isSelected = selected == value
    val colors = if (isDark) {
        FilterChipDefaults.filterChipColors(
            containerColor = Ink.PanelHigh,
            labelColor = Ink.Paper,
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            disabledContainerColor = Ink.Panel,
            disabledLabelColor = OledFieldPlaceholder,
            disabledSelectedContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
        )
    } else {
        FilterChipDefaults.filterChipColors()
    }
    val border = if (isDark) {
        FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = isSelected,
            borderColor = OledFieldBorder,
            selectedBorderColor = MaterialTheme.colorScheme.primary,
            borderWidth = 1.dp,
            selectedBorderWidth = 1.5.dp,
        )
    } else {
        FilterChipDefaults.filterChipBorder(enabled = enabled, selected = isSelected)
    }
    FilterChip(
        selected = isSelected,
        enabled = enabled,
        onClick = { onKind(value) },
        colors = colors,
        border = border,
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
    isDark: Boolean,
    placeholder: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    secret: Boolean = false,
    onValue: (String) -> Unit,
) {
    val invalid = status.invalidFields.contains(field)
    val colors = if (isDark) {
        OutlinedTextFieldDefaults.colors(
            focusedContainerColor = Ink.Black,
            unfocusedContainerColor = Ink.Black,
            errorContainerColor = Ink.Black,
            focusedTextColor = Ink.Paper,
            unfocusedTextColor = Ink.Paper,
            errorTextColor = Ink.Paper,
            focusedLabelColor = MaterialTheme.colorScheme.primary,
            unfocusedLabelColor = OledFieldLabel,
            errorLabelColor = Ink.Alarm,
            focusedPlaceholderColor = OledFieldPlaceholder,
            unfocusedPlaceholderColor = OledFieldPlaceholder,
            focusedBorderColor = MaterialTheme.colorScheme.primary,
            unfocusedBorderColor = OledFieldBorder,
            errorBorderColor = Ink.Alarm,
            cursorColor = MaterialTheme.colorScheme.primary,
            errorSupportingTextColor = Ink.Alarm,
        )
    } else {
        OutlinedTextFieldDefaults.colors()
    }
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
        colors = colors,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CheckRow(
    labelRes: Int,
    checked: Boolean,
    isDark: Boolean,
    onChecked: (Boolean) -> Unit,
) {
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
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            colors = if (isDark) {
                CheckboxDefaults.colors(
                    checkedColor = MaterialTheme.colorScheme.primary,
                    checkmarkColor = MaterialTheme.colorScheme.onPrimary,
                    uncheckedColor = OledUnchecked,
                )
            } else {
                CheckboxDefaults.colors()
            },
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isDark) Ink.Paper else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun FormActionBar(
    status: ServerFormStatus,
    isDark: Boolean,
    topBarColor: Color,
    hairlineColor: Color,
    onTest: () -> Unit,
    onSave: () -> Unit,
) {
    Surface(
        color = topBarColor,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(thickness = 1.dp, color = hairlineColor)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                status.testResult?.let { TestResultLine(result = it) }
                if (status.saveBlocked) {
                    Text(
                        text = status.saveError ?: stringResource(R.string.remote_invalid_details),
                        color = Ink.Alarm,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FormActionButtons(
                    testing = status.testing,
                    isDark = isDark,
                    onTest = onTest,
                    onSave = onSave,
                )
            }
        }
    }
}

@Composable
private fun FormActionButtons(
    testing: Boolean,
    isDark: Boolean,
    onTest: () -> Unit,
    onSave: () -> Unit,
) {
    val testLabel = stringResource(R.string.remote_test_connection)
    val saveLabel = stringResource(R.string.remote_save)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            onClick = onTest,
            enabled = !testing,
            border = BorderStroke(1.dp, if (isDark) OledFieldBorder else MaterialTheme.colorScheme.outline),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = if (isDark) Ink.Paper else MaterialTheme.colorScheme.primary,
            ),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .semantics { contentDescription = testLabel },
        ) {
            if (testing) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(20.dp)
                        .semantics { contentDescription = testLabel },
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Text(testLabel)
            }
        }
        Button(
            onClick = onSave,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .semantics { contentDescription = saveLabel },
        ) {
            Text(saveLabel)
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
        color = if (result == ConnectionResult.Ok) Ink.SignalOnline else Ink.Alarm,
        style = MaterialTheme.typography.bodySmall,
    )
}
