package com.varuna.opendash.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.varuna.opendash.R
import com.varuna.opendash.Session
import com.varuna.opendash.data.FaultTexts
import com.varuna.opendash.data.PluginRepository
import com.varuna.opendash.data.Settings
import com.varuna.opendash.obd.Diagnostics
import com.varuna.opendash.obd.Fault
import com.varuna.opendash.obd.ModuleFaults
import com.varuna.opendash.obd.Readiness
import com.varuna.opendash.protocol.KLine
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Fault codes first, then readiness monitors.
 *
 * That order because it is the order of the questions people arrive with: what
 * is wrong, and will it pass an inspection. Readiness is the second one — a car
 * with no faults still fails if its monitors have not completed since the codes
 * were cleared, and the only cure for that is more driving.
 */
@Composable
fun HealthScreen(plugins: PluginRepository, settings: Settings) {
    var readiness by remember { mutableStateOf<Readiness?>(null) }
    // By the module that said it. Null when nobody answered.
    var obd by remember { mutableStateOf<Map<Int, List<Fault>>?>(null) }
    var meanings by remember { mutableStateOf<Map<Pair<Int, String>, FaultTexts.Meaning>>(emptyMap()) }
    var read by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Button(
            enabled = !busy && Session.state == Session.State.CHANNEL_OPEN,
            onClick = {
                busy = true
                thread {
                    try {
                        // Guarded because this runs on a worker thread, and an
                        // exception with nobody to catch it takes the process
                        // down rather than the screen.
                        Session.guarded {
                            readiness = Session.diagnostics.readiness()
                            val found = Session.diagnostics.obdFaults()
                            meanings = meaningsOf(plugins, settings, found.orEmpty())
                            obd = found
                            read = true
                        }
                    } finally {
                        busy = false
                    }
                }
            },
        ) {
            Text(
                if (busy) stringResource(R.string.state_working)
                else stringResource(R.string.health_read)
            )
        }
        ErrorLine(Session.lastError)

        ModuleFaultsPanel(plugins, settings, enabled = !busy)

        if (!read) {
            Hint(
                if (Session.state == Session.State.CHANNEL_OPEN) {
                    stringResource(R.string.health_empty)
                } else {
                    stringResource(R.string.error_no_channel)
                },
                modifier = Modifier.padding(top = 16.dp),
            )
            return@Column
        }

        Section(stringResource(R.string.faults))
        Panel {
            val lists = obd
            if (lists == null || lists.values.all { it.isEmpty() }) {
                Text(
                    stringResource(if (lists == null) R.string.faults_no_answer else R.string.faults_none),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                for ((module, faults) in lists) for (f in faults) {
                    FaultRow(f, meanings[module to f.hex], address(module).takeIf { lists.size > 1 })
                }
            }
            Hint(stringResource(R.string.faults_hint))
        }

        val r = readiness ?: return@Column

        Section(stringResource(R.string.monitors))
        Panel {
            StatusLine(
                text = if (r.milOn) stringResource(R.string.health_mil_on)
                else stringResource(R.string.health_mil_off),
                colour = if (r.milOn) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.tertiary,
            )
            Text(
                stringResource(R.string.health_fault_count, r.faultCount),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                if (r.compressionIgnition) stringResource(R.string.health_diesel)
                else stringResource(R.string.health_petrol),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (r.allComplete) stringResource(R.string.monitors_all_complete)
                else stringResource(R.string.monitors_pending),
                style = MaterialTheme.typography.bodyMedium,
                color = if (r.allComplete) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Panel(modifier = Modifier.padding(top = 8.dp)) {
            for ((name, supported, complete) in r.monitors) {
                if (!supported) continue
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (complete) stringResource(R.string.monitors_complete)
                        else stringResource(R.string.monitors_incomplete),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (complete) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

private fun address(module: Int) = if (KLine.isKLine(module)) KLine.text(module) else String.format(Locale.ROOT, "0x%03X", module)

/** What the catalogue in use says about each list. Blocking. */
private fun meaningsOf(
    plugins: PluginRepository,
    settings: Settings,
    lists: Map<Int, List<Fault>>,
): Map<Pair<Int, String>, FaultTexts.Meaning> {
    val c = Session.catalogue ?: return emptyMap()
    val out = HashMap<Pair<Int, String>, FaultTexts.Meaning>()
    for ((module, faults) in lists) {
        if (faults.isEmpty()) continue
        // A text that cannot be read is a code without a text, not a lost list.
        runCatching {
            plugins.meaningsOf(c, module, settings.catalogueModel, faults, settings.catalogueLanguage)
        }.getOrDefault(emptyMap()).forEach { (hex, m) -> out[module to hex] = m }
    }
    return out
}

/**
 * Every module's own fault memory.
 *
 * Which modules to ask comes from the catalogue in use, kept to the chosen
 * model, or from the last sweep, or from the addresses the protocol has.
 */
@Composable
private fun ModuleFaultsPanel(plugins: PluginRepository, settings: Settings, enabled: Boolean) {
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }
    var results by remember { mutableStateOf<List<ModuleFaults>?>(null) }
    var meanings by remember { mutableStateOf<Map<Pair<Int, String>, FaultTexts.Meaning>>(emptyMap()) }
    val context = LocalContext.current
    val c = Session.catalogue

    fun nameOf(module: Int): String {
        val names = c?.modulesByAddress?.get(module).orEmpty()
        val model = settings.catalogueModel
        val short = names.filter { it in Session.modulesFound }
            .ifEmpty { names.filter { model.isEmpty() || c?.modelOf(it) == model } }
            .map { c!!.shortName(it).substringBefore(" · ") }.distinct()
        // Several modules can sit at an address. With the car's own known, or
        // a couple of the model's, all are said; a dozen says nothing.
        return address(module) + (if (short.size in 1..3) "  " + short.joinToString(" / ") else "")
    }

    Section(stringResource(R.string.faults_modules))
    Panel {
        Button(
            enabled = enabled && !busy && Session.state == Session.State.CHANNEL_OPEN,
            onClick = {
                busy = true
                thread {
                    try {
                        Session.guarded {
                            val d = Session.diagnostics
                            if (Session.vehicle == null) Session.vehicle = d.identify()
                            if (c?.uds == true) d.uds = true
                            val model = settings.catalogueModel
                            val listed = c?.takeIf { it.uds }?.let { cat ->
                                cat.namedModules.filter { model.isNotEmpty() && cat.modelOf(it) == model }
                                    .flatMap { cat.addressesByModule[it].orEmpty() }
                            }.orEmpty().filter { (it in 1..0x7ff && it != Diagnostics.FUNCTIONAL) || KLine.isKLine(it) }
                            val candidates = listed.distinct().sorted().ifEmpty { null }
                            val total = candidates?.size ?: if (d.uds) 8 else Diagnostics.MODULES.size
                            var n = 0
                            val present = d.modulesPresent(candidates) { progress = Triple(it, ++n, total) }
                            Session.modulesPresent = present
                            val lists = present.mapIndexed { i, module ->
                                progress = Triple(module, i + 1, present.size)
                                d.moduleFaults(module)
                            }
                            meanings = meaningsOf(plugins, settings, lists.associate { it.module to it.faults })
                            results = lists
                        }
                    } finally {
                        progress = null
                        busy = false
                    }
                }
            },
        ) { Text(stringResource(if (busy) R.string.state_working else R.string.faults_modules_read)) }
        progress?.let { (module, i, n) ->
            Text(
                stringResource(R.string.faults_modules_busy, address(module), i, n),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val lists = results
        if (lists == null) {
            Hint(stringResource(R.string.faults_modules_hint))
            return@Panel
        }
        Text(
            if (lists.isEmpty()) stringResource(R.string.faults_no_answer)
            else stringResource(R.string.faults_modules_summary, lists.size, lists.sumOf { it.faults.size }),
            style = MaterialTheme.typography.bodyMedium,
        )
        for (m in lists.sortedByDescending { it.faults.size }) {
            Text(
                nameOf(m.module),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 10.dp),
            )
            when {
                m.outcome == ModuleFaults.Outcome.REFUSED -> Hint(stringResource(R.string.faults_module_refused))
                m.outcome == ModuleFaults.Outcome.SILENT -> Hint(stringResource(R.string.faults_no_answer))
                m.faults.isEmpty() -> Hint(stringResource(R.string.faults_module_clean))
                else -> m.faults.forEach { FaultRow(it, meanings[m.module to it.hex], null) }
            }
        }
        if (lists.any { it.faults.isNotEmpty() }) {
            TextButton(onClick = {
                // No VIN in it: this is text made to be pasted to somebody.
                val text = lists.filter { it.faults.isNotEmpty() }.joinToString("\n\n") { m ->
                    nameOf(m.module) + "\n" + m.faults.joinToString("\n") { f ->
                        val meaning = meanings[m.module to f.hex]
                        "  " + shown(f, meaning) + "  " + f.kind.name.lowercase(Locale.ROOT) +
                            (meaning?.let { "  " + it.text } ?: "")
                    }
                }
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("opendash faults", text))
            }) { Text(stringResource(R.string.action_copy)) }
        }
    }
}

/**
 * How a code is written: the catalogue's way when it has one. A VW group
 * module's three bytes are the maker's own number, not SAE, and only the
 * catalogue knows the code the factory tool shows for it.
 */
private fun shown(f: Fault, meaning: FaultTexts.Meaning?): String =
    meaning?.code?.takeIf { it.isNotEmpty() } ?: f.code

@Composable
private fun FaultRow(f: Fault, meaning: FaultTexts.Meaning?, from: String?) {
    val severe = f.kind == Fault.Kind.CURRENT || f.kind == Fault.Kind.STORED
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                shown(f, meaning),
                style = MaterialTheme.typography.titleMedium,
                color = if (severe) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                listOfNotNull(
                    from,
                    stringResource(
                        when (f.kind) {
                            Fault.Kind.CURRENT -> R.string.faults_current
                            Fault.Kind.STORED -> R.string.faults_stored
                            Fault.Kind.PENDING -> R.string.faults_pending
                            Fault.Kind.PERMANENT -> R.string.faults_permanent
                        }
                    ),
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        meaning?.let {
            Text(
                it.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
