package com.kira3.imageripping.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.UsbOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kira3.imageripping.R
import com.kira3.imageripping.Tasks
import com.kira3.imageripping.rip.ChdResult
import com.kira3.imageripping.rip.ConflictStage
import com.kira3.imageripping.rip.DatStore
import com.kira3.imageripping.rip.OverwriteChoice
import com.kira3.imageripping.rip.RedumpMatch
import com.kira3.imageripping.rip.RipProgress
import com.kira3.imageripping.rip.RipResult
import com.kira3.imageripping.rip.SavedDisc
import com.kira3.imageripping.rip.SavedGdiDisc

/** 画面に出す設定まわりの状態。吸い出し・診断の進行は [Tasks.State] から来る。 */
class MainUiState {
    var driveName by mutableStateOf<String?>(null)
    var outputFolder by mutableStateOf<String?>(null)
    var dats by mutableStateOf<List<DatStore.Entry>>(emptyList())
    var datImporting by mutableStateOf(false)
    var useRedumpNames by mutableStateOf(true)

    /** 開いているダイアログ。null は閉じている。 */
    var showDats by mutableStateOf(false)
    var importResult by mutableStateOf<List<String>?>(null)
    var verifyChoices by mutableStateOf<List<SavedDisc>?>(null)
    var convertChoices by mutableStateOf<List<SavedDisc>?>(null)
    var gdiConvertChoices by mutableStateOf<List<SavedGdiDisc>?>(null)
}

class MainActions(
    val onRip: () -> Unit,
    val onDiagnostics: () -> Unit,
    val onVerify: () -> Unit,
    val onCopyLog: () -> Unit,
    val onPickFolder: () -> Unit,
    val onAddDat: () -> Unit,
    val onDeleteDats: () -> Unit,
    val onVerifyDisc: (SavedDisc) -> Unit,
    val onVerifyAll: (List<SavedDisc>) -> Unit,
    val onVerifyPickFolder: () -> Unit,
    val onVerifyPickFiles: () -> Unit,
    val onConvert: () -> Unit,
    val onConvertDisc: (SavedDisc) -> Unit,
    val onConvertPickFiles: () -> Unit,
    val onConvertGdi: () -> Unit,
    val onConvertGdiDisc: (SavedGdiDisc) -> Unit,
    val onConvertGdiPickFolder: () -> Unit,
    val onDeleteSources: (ChdResult) -> Unit,
    val onKeepSources: () -> Unit,
    val onAnswer: (Tasks.OverwriteQuestion, OverwriteChoice) -> Unit,
    val onDismissResult: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(ui: MainUiState, task: Tasks.State, actions: MainActions) {
    val cancellable = task.running && (task.kind == Tasks.Kind.RIP || task.kind == Tasks.Kind.VERIFY || task.kind == Tasks.Kind.CONVERT)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = { OverflowMenu(enabled = !task.running, actions) },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DriveCard(ui.driveName)
            RipButton(
                running = cancellable,
                enabled = !task.running || cancellable,
                onClick = actions.onRip,
            )
            if (cancellable) {
                ProgressCard(task.progress)
            } else if (task.running) {
                BusyCard(stringResource(R.string.running_diagnostics))
            }
            if (!task.running) task.outcome?.let { ResultCard(it, actions.onDismissResult) }
            SettingsCard(ui, actions)
            LogCard(task)
            Spacer(Modifier.height(8.dp))
        }
    }
    Dialogs(ui, task, actions)
}

@Composable
private fun OverflowMenu(enabled: Boolean, actions: MainActions) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.more))
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.run_diagnostics)) },
            enabled = enabled,
            onClick = { open = false; actions.onDiagnostics() },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.verify)) },
            enabled = enabled,
            onClick = { open = false; actions.onVerify() },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.convert)) },
            enabled = enabled,
            onClick = { open = false; actions.onConvert() },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.convert_gdi_redump)) },
            enabled = enabled,
            onClick = { open = false; actions.onConvertGdi() },
        )
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.copy_log)) },
            onClick = { open = false; actions.onCopyLog() },
        )
    }
}

@Composable
private fun DriveCard(driveName: String?) {
    val connected = driveName != null
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (connected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (connected) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                if (connected) Icons.Rounded.Album else Icons.Rounded.UsbOff,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
            )
            Column {
                Text(
                    if (connected) stringResource(R.string.drive_ready) else stringResource(R.string.drive_none),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    driveName ?: stringResource(R.string.drive_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RipButton(running: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        colors = if (running) {
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        } else ButtonDefaults.buttonColors(),
    ) {
        Icon(if (running) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(if (running) R.string.cancel else R.string.rip_start),
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
private fun ProgressCard(progress: RipProgress?) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (progress == null) {
                Text(stringResource(R.string.preparing), style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                return@Column
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Text(
                    progress.label,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("%.1f%%".format(progress.fraction * 100), style = MaterialTheme.typography.headlineSmall)
            }
            LinearProgressIndicator(progress = { progress.fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
            val remaining = progress.remainingSeconds?.toInt()?.let { "%d:%02d".format(it / 60, it % 60) } ?: "--:--"
            Text(
                stringResource(R.string.progress_stats, progress.bytesPerSecond / 1_048_576, remaining),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BusyCard(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.titleMedium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

/** 吸い出しの結果。Redumpとの一致を色とアイコンで大きく見せ、ハッシュなどは詳細に畳む。 */
@Composable
private fun ResultCard(outcome: Tasks.Outcome, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val view = resultView(outcome)
    val (container, content) = when (view.tone) {
        ResultTone.GOOD -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        ResultTone.WARN -> scheme.secondaryContainer to scheme.onSecondaryContainer
        ResultTone.BAD -> scheme.errorContainer to scheme.onErrorContainer
        ResultTone.NEUTRAL -> scheme.surfaceContainerHigh to scheme.onSurface
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = container, contentColor = content)) {
        Column(Modifier.padding(start = 20.dp, top = 16.dp, end = 8.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(view.icon, contentDescription = null, modifier = Modifier.size(40.dp).padding(top = 4.dp))
                Column(Modifier.weight(1f).padding(top = 4.dp)) {
                    Text(view.title, style = MaterialTheme.typography.titleLarge)
                    view.subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.close))
                }
            }
            if (view.facts.isNotEmpty()) {
                Column(Modifier.padding(top = 8.dp, end = 12.dp)) {
                    view.facts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (view.details.isNotEmpty()) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(R.string.result_details))
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
                }
                if (expanded) {
                    SelectionContainer {
                        Text(
                            view.details,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            modifier = Modifier.padding(end = 12.dp, bottom = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

private enum class ResultTone { GOOD, WARN, BAD, NEUTRAL }

private class ResultView(
    val tone: ResultTone,
    val icon: ImageVector,
    val title: String,
    val subtitle: String?,
    val facts: List<String> = emptyList(),
    val details: String = "",
)

@Composable
private fun resultView(outcome: Tasks.Outcome): ResultView = when (outcome) {
    is Tasks.Outcome.Failed -> ResultView(
        ResultTone.BAD, Icons.Rounded.Error, stringResource(R.string.rip_failed), outcome.message,
    )
    Tasks.Outcome.Cancelled -> ResultView(
        ResultTone.NEUTRAL, Icons.Rounded.Info,
        stringResource(R.string.result_cancelled_title), stringResource(R.string.result_cancelled_summary),
    )
    is Tasks.Outcome.Success -> successView(outcome.result)
}

@Composable
private fun successView(result: RipResult): ResultView {
    val bad = result.badSectors
    val match = result.redump
    val badText = stringResource(R.string.result_bad_sectors, bad.size)
    val (tone, icon, title) = when {
        bad.isNotEmpty() -> Triple(ResultTone.BAD, Icons.Rounded.Error, R.string.result_bad_title)
        match is RedumpMatch.Verified -> Triple(ResultTone.GOOD, Icons.Rounded.CheckCircle, R.string.result_verified_title)
        match is RedumpMatch.Partial -> Triple(ResultTone.WARN, Icons.Rounded.Warning, R.string.result_partial_title)
        match == RedumpMatch.NotFound -> Triple(ResultTone.WARN, Icons.Rounded.Warning, R.string.result_notfound_title)
        else -> Triple(ResultTone.NEUTRAL, Icons.Rounded.CheckCircle, R.string.result_done_title)
    }
    val matchText = when (match) {
        is RedumpMatch.Verified -> match.game
        is RedumpMatch.Partial ->
            stringResource(R.string.result_partial_summary, match.matched, match.total, match.games.joinToString())
        RedumpMatch.NotFound -> stringResource(R.string.result_notfound_summary)
        null -> stringResource(R.string.result_no_dat_summary)
    }
    val totalMib = result.files.sumOf { it.size } / 1_048_576.0
    val facts = buildList {
        if (bad.isNotEmpty()) add(badText)
        if (match is RedumpMatch.Verified) add(stringResource(R.string.result_dat, match.dat))
        add(stringResource(R.string.result_saved_as, result.name))
        add(stringResource(R.string.result_files, result.files.size, totalMib))
    }
    val details = buildString {
        result.files.forEach {
            appendLine(it.fileName)
            appendLine("  CRC32 ${it.crc32}")
            appendLine("  MD5   ${it.md5}")
            appendLine("  SHA-1 ${it.sha1}")
        }
        if (bad.isNotEmpty()) {
            append("\nBad sectors (LBA): ${bad.take(50).joinToString()}")
            if (bad.size > 50) append(" …")
        }
    }.trimEnd()
    return ResultView(tone, icon, stringResource(title), matchText, facts, details)
}

@Composable
private fun SettingsCard(ui: MainUiState, actions: MainActions) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        val transparent = ListItemDefaults.colors(containerColor = Color.Transparent)
        SettingRow(
            icon = Icons.Rounded.FolderOpen,
            title = stringResource(R.string.output_label),
            summary = ui.outputFolder ?: stringResource(R.string.not_set),
            action = stringResource(R.string.change_folder),
            onClick = actions.onPickFolder,
        )
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        SettingRow(
            icon = Icons.Rounded.Description,
            title = stringResource(R.string.dat_label),
            summary = when {
                ui.datImporting -> stringResource(R.string.dat_importing).substringAfter(": ")
                ui.dats.isEmpty() -> stringResource(R.string.dat_none_short)
                else -> stringResource(R.string.dat_count, ui.dats.size)
            },
            action = stringResource(R.string.add_dat),
            onClick = actions.onAddDat,
            onRowClick = { ui.showDats = true },
        )
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        ListItem(
            headlineContent = { Text(stringResource(R.string.redump_names_title)) },
            supportingContent = { Text(stringResource(R.string.redump_names_summary)) },
            trailingContent = { Switch(checked = ui.useRedumpNames, onCheckedChange = { ui.useRedumpNames = it }) },
            colors = transparent,
            modifier = Modifier.clickable { ui.useRedumpNames = !ui.useRedumpNames },
        )
    }
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    summary: String,
    action: String,
    onClick: () -> Unit,
    onRowClick: (() -> Unit)? = null,
) {
    ListItem(
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(title) },
        supportingContent = { Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = { TextButton(onClick = onClick) { Text(action) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = if (onRowClick != null) Modifier.clickable(onClick = onRowClick) else Modifier,
    )
}

@Composable
private fun LogCard(task: Tasks.State) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // 診断や照合は結果がログに出るので、始まったら開く
    LaunchedEffect(task.generation) {
        if (task.running && task.kind != Tasks.Kind.RIP) expanded = true
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.log_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (task.lines.isNotEmpty()) {
                Text(
                    "${task.lines.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
        }
        if (expanded) {
            val scroll = rememberScrollState()
            val text = remember(task.generation, task.lines.size) { task.lines.joinToString("\n") }
            LaunchedEffect(text) { scroll.scrollTo(scroll.maxValue) }
            SelectionContainer {
                Text(
                    text.ifEmpty { stringResource(R.string.log_empty) },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(scroll)
                        .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun Dialogs(ui: MainUiState, task: Tasks.State, actions: MainActions) {
    val question = task.question
    if (question != null) OverwriteDialog(question, actions.onAnswer)

    if (ui.showDats) {
        AlertDialog(
            onDismissRequest = { ui.showDats = false },
            title = { Text(stringResource(R.string.dat_title)) },
            text = {
                if (ui.dats.isEmpty()) Text(stringResource(R.string.dat_help))
                else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ui.dats.forEach {
                        Column {
                            Text(it.name, style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(R.string.dat_entry_summary, it.version, it.games), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { ui.showDats = false }) { Text(stringResource(R.string.close)) } },
            dismissButton = if (ui.dats.isEmpty()) null else {
                { TextButton(onClick = { ui.showDats = false; actions.onDeleteDats() }) { Text(stringResource(R.string.delete_all)) } }
            },
        )
    }

    ui.importResult?.let { lines ->
        AlertDialog(
            onDismissRequest = { ui.importResult = null },
            title = { Text(stringResource(R.string.dat_import_result)) },
            text = { Text(lines.joinToString("\n"), modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { ui.importResult = null }) { Text(stringResource(R.string.close)) } },
        )
    }

    ui.verifyChoices?.let { discs ->
        AlertDialog(
            onDismissRequest = { ui.verifyChoices = null },
            title = { Text(stringResource(R.string.verify_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (discs.size >= 2) {
                        ListItem(
                            headlineContent = {
                                Text(
                                    stringResource(R.string.verify_all, discs.size),
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { ui.verifyChoices = null; actions.onVerifyAll(discs) },
                        )
                        HorizontalDivider()
                    }
                    discs.forEach { disc ->
                        ListItem(
                            headlineContent = { Text(disc.name) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { ui.verifyChoices = null; actions.onVerifyDisc(disc) },
                        )
                    }
                    if (discs.isNotEmpty()) HorizontalDivider()
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.verify_pick_folder)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { ui.verifyChoices = null; actions.onVerifyPickFolder() },
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.verify_pick_files)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { ui.verifyChoices = null; actions.onVerifyPickFiles() },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { ui.verifyChoices = null }) { Text(stringResource(R.string.close)) } },
        )
    }

    ui.gdiConvertChoices?.let { discs ->
        AlertDialog(
            onDismissRequest = { ui.gdiConvertChoices = null },
            title = { Text(stringResource(R.string.convert_gdi_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    discs.forEach { disc ->
                        ListItem(
                            headlineContent = { Text(disc.name) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { ui.gdiConvertChoices = null; actions.onConvertGdiDisc(disc) },
                        )
                    }
                    if (discs.isNotEmpty()) HorizontalDivider()
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.verify_pick_folder)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { ui.gdiConvertChoices = null; actions.onConvertGdiPickFolder() },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { ui.gdiConvertChoices = null }) { Text(stringResource(R.string.close)) } },
        )
    }

    ui.convertChoices?.let { discs ->
        AlertDialog(
            onDismissRequest = { ui.convertChoices = null },
            title = { Text(stringResource(R.string.convert_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    discs.forEach { disc ->
                        ListItem(
                            headlineContent = { Text(disc.name) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { ui.convertChoices = null; actions.onConvertDisc(disc) },
                        )
                    }
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.verify_pick_files)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { ui.convertChoices = null; actions.onConvertPickFiles() },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { ui.convertChoices = null }) { Text(stringResource(R.string.close)) } },
        )
    }

    task.conversion?.let { done ->
        val sources = done.sources
        AlertDialog(
            onDismissRequest = actions.onKeepSources,
            title = { Text(stringResource(R.string.convert_done_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(
                        R.string.convert_done_message,
                        done.path.substringAfterLast('/'),
                        done.sourceBytes / 1_048_576.0,
                        done.chdBytes / 1_048_576.0,
                    ))
                    Text(stringResource(R.string.convert_delete_question) + "\n\n" + sources.joinToString("\n") { it.name })
                }
            },
            confirmButton = { TextButton(onClick = { actions.onKeepSources(); actions.onDeleteSources(done) }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = actions.onKeepSources) { Text(stringResource(R.string.keep_files)) } },
        )
    }
}

@Composable
private fun OverwriteDialog(
    question: Tasks.OverwriteQuestion,
    onAnswer: (Tasks.OverwriteQuestion, OverwriteChoice) -> Unit,
) {
    val intro = when (question.stage) {
        ConflictStage.BEFORE_RIP -> R.string.overwrite_message
        ConflictStage.REDUMP_NAME -> R.string.rename_conflict_message
        ConflictStage.AFTER_RIP -> R.string.after_rip_conflict_message
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.overwrite_title)) },
        text = {
            Text(
                stringResource(intro) + "\n\n" + question.conflicts.joinToString("\n"),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onAnswer(question, OverwriteChoice.RENAME) }) { Text(stringResource(R.string.save_as_new)) }
                TextButton(onClick = { onAnswer(question, OverwriteChoice.OVERWRITE) }) { Text(stringResource(R.string.overwrite)) }
            }
        },
        // 吸い出し後に仮の名前から変える場合、「変えない」は別名で保存と同じなので出さない
        dismissButton = if (question.stage == ConflictStage.AFTER_RIP) null else {
            {
                val label = if (question.stage == ConflictStage.REDUMP_NAME) R.string.keep_names else R.string.cancel
                TextButton(onClick = { onAnswer(question, OverwriteChoice.CANCEL) }) { Text(stringResource(label)) }
            }
        },
    )
}
