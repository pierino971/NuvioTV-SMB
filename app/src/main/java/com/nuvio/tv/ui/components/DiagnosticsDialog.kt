@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.data.backup.BackupFileResult
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionRow
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PreviousCrashNoticeDialog(
    report: String,
    onViewDetails: () -> Unit,
    onDismiss: () -> Unit
) {
    val preview = remember(report) {
        report.lineSequence().take(14).joinToString("\n").take(1200)
    }
    NuvioDialog(
        onDismiss = onDismiss,
        title = "Previous Crash Detected",
        subtitle = "The app exited unexpectedly during the last session.",
        width = 700.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                .padding(12.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = NuvioTheme.colors.TextSecondary
            )
        }
        SettingsDialogActionRow {
            SettingsDialogActionButton(text = "Dismiss", onClick = onDismiss)
            SettingsDialogActionButton(text = "View Diagnostics", onClick = onViewDetails, primary = true)
        }
    }
}

@Composable
fun DiagnosticsDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recentErrors by AppDiagnostics.recentErrors.collectAsState()
    val lastCrash by AppDiagnostics.lastCrashReport.collectAsState()
    var reportText by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(recentErrors, lastCrash) {
        reportText = withContext(Dispatchers.IO) { AppDiagnostics.buildFullReport() }
    }

    NuvioDialog(
        onDismiss = onDismiss,
        title = "Diagnostics & Crash Logs",
        subtitle = "${recentErrors.size} recent error(s) captured",
        width = 780.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 340.dp)
                .background(NuvioTheme.colors.Background, RoundedCornerShape(10.dp))
                .border(1.dp, NuvioTheme.colors.Border, RoundedCornerShape(10.dp))
                .padding(12.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = reportText.ifBlank { "No errors or crashes recorded." },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = NuvioTheme.colors.TextPrimary
            )
        }
        statusMessage?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.Secondary
            )
        }
        SettingsDialogActionRow {
            SettingsDialogActionButton(
                text = "Clear",
                onClick = {
                    scope.launch {
                        val refreshed = withContext(Dispatchers.IO) {
                            AppDiagnostics.clearLogs()
                            AppDiagnostics.buildFullReport()
                        }
                        reportText = refreshed
                        statusMessage = "Logs cleared."
                    }
                }
            )
            SettingsDialogActionButton(
                text = "Copy",
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Nuvio Diagnostics", reportText))
                    Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                }
            )
            SettingsDialogActionButton(
                text = "Export",
                onClick = {
                    scope.launch {
                        when (val result = AppDiagnostics.exportReportToFile()) {
                            is BackupFileResult.Success -> statusMessage = "Saved: ${result.displayPath}"
                            BackupFileResult.Cancelled -> Unit
                            is BackupFileResult.Error -> statusMessage = "Export failed: ${result.message}"
                        }
                    }
                }
            )
            SettingsDialogActionButton(text = "Close", onClick = onDismiss, primary = true)
        }
    }
}
