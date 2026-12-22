package com.varuna.opendash.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.varuna.opendash.R
import com.varuna.opendash.Session
import com.varuna.opendash.data.CarProfile
import com.varuna.opendash.data.Catalogue
import com.varuna.opendash.data.Fitting
import com.varuna.opendash.data.Packed
import com.varuna.opendash.data.Monitor
import com.varuna.opendash.data.Presets
import com.varuna.opendash.data.PluginRepository
import com.varuna.opendash.data.Settings
import com.varuna.opendash.data.Telemetry
import com.varuna.opendash.obd.Actuation
import com.varuna.opendash.obd.Actuators
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.SettingsRemote
import com.varuna.opendash.obd.Diagnostics
import com.varuna.opendash.obd.Identifiers
import com.varuna.opendash.obd.Stream
import com.varuna.opendash.ui.theme.ValueStyle
import java.util.Locale
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Live values, as numbers and as lines.
 *
 * ## What this screen is for, and what it was doing instead
 *
 * Three jobs live here and only one of them is the point. Choosing a catalogue
 * and a module is done once. Picking the dozen rows to watch is done at the
 * start of a session. **Watching them is done for two and a half hours.**
 *
 * The old layout showed all three at once, stacked, with the setup panel as the
 * first item of the same scrolling list as the values. On a phone held upright
 * that meant the job you do for hours was below the job you do once, and it
 * fought for width with a row of four chips that did not fit. Folding the panel
 * helped and did not fix it: a fold is still a thing on the screen, and it
 * unfolds itself every time the module changes.
 *
 * So: **one mode at a time.**
 *
 *  - A header that is always there and never more than two lines. It says what
 *    is going on and carries the one button that matters — Scan, then Start,
 *    then Stop.
 *  - Under it, the whole rest of the screen, given to exactly one thing: the
 *    values and charts while a run is going, the picker when it is not.
 *  - Everything else — catalogue, module, variant, the probe, recording, fast
 *    mode, the chart count, actuation — in two sheets that slide over the top
 *    and go away again. A sheet can be as tall as it likes without stealing a
 *    pixel from the list underneath.
 *
 * Everything selected is polled round-robin unless fast mode is on, because
 * there is one bus and one socket. Twenty parameters therefore refresh twenty
 * times more slowly than one, which is why the measured rate sits in the header
 * rather than being left as a surprise.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(
    monitor: Monitor,
    plugins: PluginRepository,
    settings: Settings,
    authenticate: Authenticate,
) {
    // A map rather than a list. Membership is tested once per visible row
    // and again for every row when the selection is collected, and a list makes
    // each of those a scan: with a few thousand parameters on screen that is
    // millions of comparisons on the main thread, which is a frozen app and
    // then a dead one.
    val selected = remember { mutableStateMapOf<String, Unit>() }
    var rows by remember { mutableStateOf<List<Item>>(emptyList()) }
    // Held by the session, so that going to look at the fault codes and back
    // does not lose it, and so that the fault codes can be named with it.
    val catalogue = Session.catalogue
    var loading by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    // On by default. The cost of a recording nobody wanted is 600 kB; the
    // cost of a drive nobody recorded is the drive.
    var record by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }

    var streaming by remember { mutableStateOf(true) }

    // The two sheets. Nothing on this screen is hidden behind them that has to
    // be seen while driving; everything behind them is a decision taken once.
    var showSetup by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    // And the third, which is where a recording is actually designed:
    // what shares a frame with what. See LayoutSheet.
    var showLayout by remember { mutableStateOf(false) }

    // What this car answered when it was asked, and whether the list is being
    // kept to it. See CarProfile: the catalogue cannot say which of a marque's
    // configurations is parked outside, so the car is asked once and the answer
    // is remembered.
    val context = LocalContext.current
    val profiles = remember { CarProfile(context) }
    var profileVin by remember { mutableStateOf("") }
    var answered by remember { mutableStateOf<Set<Int>?>(null) }
    // How wide the module's answer was, per identifier. The catalogue lists
    // rows of several widths under one identifier and only the car knows which
    // applies — see CarProfile.widths.
    var widths by remember { mutableStateOf<Map<Int, Int>>(emptyMap()) }
    var probing by remember { mutableStateOf(false) }
    var probeDone by remember { mutableIntStateOf(0) }
    var probeTotal by remember { mutableIntStateOf(0) }
    var keepToCar by remember { mutableStateOf(true) }

    // Seeing the selection, and naming it. See the picker below.
    var onlySelected by remember { mutableStateOf(false) }
    // And seeing only what the module drives. See Actuation for what the
    // padlock on those rows means and, just as importantly, what it does not.
    var onlyCommandable by remember { mutableStateOf(false) }
    var releasing by remember { mutableStateOf(false) }
    var releaseNote by remember { mutableStateOf<Int?>(null) }
    val presets = remember { Presets(context) }
    var presetRevision by remember { mutableIntStateOf(0) }
    val presetNames = remember(settings.catalogueModule, presetRevision, rows) {
        // The module's own, then the ones of no module in particular that fit it.
        (presets.names(settings.catalogueModule) + presets.shared(rows.mapTo(HashSet()) { it.key })).distinct()
    }

    /** A group's rows as this list has them. One of no module names every engine's, so the rest of those are not missing. */
    fun presetKeys(name: String): List<String> {
        val keys = presets.load(settings.catalogueModule, name)
        if (presets.has(settings.catalogueModule, name)) return matchPresetKeys(keys, rows)
        val present = rows.mapTo(HashSet()) { it.key }
        return keys.filter { it in present }
    }
    var showPresets by remember { mutableStateOf(false) }
    // What the last group action did. Applying a group can select nothing at
    // all — a profile written for one variant names rows another does not have
    // — and that has to be said rather than left to look like a dead button.
    var presetNote by remember { mutableStateOf<String?>(null) }
    // Which group the selection came from, or null when it was built by hand.
    // Cleared the moment a row is ticked or unticked, because from then on
    // what is on screen is no longer that group.
    var appliedPreset by remember { mutableStateOf<String?>(null) }
    // And in what order it listed them. That order decides which identifiers
    // share a packet — and two in the same packet arrive in the same frame, at
    // the same instant. A profile that pairs the air mass with its target only
    // means something if the pairing survives to the declaration.
    var appliedOrder by remember { mutableStateOf<List<String>>(emptyList()) }
    /**
     * Rows that ride in every round instead of taking their turn.
     *
     * Rotation buys its rate by leaving each parameter dark between its turns.
     * For almost everything that is a good trade; for road speed it is not. On
     * the 119 km run seven separate speed drops fell entirely inside a gap, one
     * of them 89 km/h down to 28 with nothing in between -- so all that can be
     * said of that braking is that it was at least 1.84 m/s2, when the one
     * event that did land inside an emission turned out to be 0.93 g.
     */
    var alwaysOn by remember { mutableStateOf<Set<String>>(emptySet()) }
    var naming by remember { mutableStateOf(false) }
    var presetName by remember { mutableStateOf("") }

    val installed = remember(plugins.revision) { plugins.installed() }

    // The actuators the catalogue lists for this car. See Actuators.
    var showActuators by remember { mutableStateOf(false) }
    val actuators = remember(plugins.revision, catalogue?.brand) {
        catalogue?.brand?.let { plugins.actuatorsOf(it) }?.let { Actuators.parse(it) }.orEmpty()
    }
    if (showActuators) {
        ActuatorsScreen(actuators, monitor, authenticate, onClose = { showActuators = false })
    }

    // A catalogue that arrives with changed profiles replaces the copies of
    // them in the list. See Presets.refreshFromCatalogue.
    LaunchedEffect(plugins.revision, catalogue?.brand) {
        val brand = catalogue?.brand ?: return@LaunchedEffect
        val text = plugins.profilesOf(brand) ?: return@LaunchedEffect
        val taken = presets.refreshFromCatalogue(brand, text)
        if (taken.isNotEmpty()) {
            presetRevision++
            presetNote = context.getString(R.string.live_presets_imported, taken.size)
        }
    }

    // Where the chosen module answers. A module name can sit at more than one
    // address across the marque, so prefer one this car actually answered on.
    fun addressFor(module: String): Int {
        val addresses = catalogue?.addressesByModule?.get(module).orEmpty()
        return addresses.firstOrNull { it in Session.modulesPresent }
            ?: addresses.firstOrNull()
            ?: Diagnostics.ENGINE
    }
    val moduleAddress = addressFor(settings.catalogueModule)

    // What the last module sweep found: module -> the variant it named itself
    // (F19E). Picking one of these from the list takes its variant with it.
    var detected by Session::modulesFound
    var detecting by remember { mutableStateOf(false) }
    var detectDone by remember { mutableIntStateOf(0) }
    var detectTotal by remember { mutableIntStateOf(0) }
    var detectNote by remember { mutableStateOf<String?>(null) }

    // The packets to declare, if the selection can be streamed at all. Only a
    // catalogue module can: a standard OBD PID is addressed to whoever answers
    // rather than to one module, so it has no packet to belong to.
    //
    // In the applied group's order when there is one, otherwise the
    // catalogue's. See appliedOrder: the order is what pairs identifiers into
    // packets, so a group that was written with a layout in mind keeps it.
    val chosenItems = run {
        val byKey = rows.filterIsInstance<Item.FromCatalogue>().associateBy { it.key }
        if (appliedOrder.isEmpty()) {
            rows.filterIsInstance<Item.FromCatalogue>().filter { it.key in selected.keys }
        } else {
            appliedOrder.mapNotNull { byKey[it] }.filter { it.key in selected.keys } +
                rows.filterIsInstance<Item.FromCatalogue>()
                    .filter { it.key in selected.keys && it.key !in appliedOrder }
        }
    }
    val chosenParameters = chosenItems.map { it.parameter }

    /**
     * Move one row in the order, which is the only thing the layout editor does.
     *
     * It writes [appliedOrder], the same list an applied group carries, so the
     * layout somebody arranges by hand and the layout a group remembers are the
     * same mechanism. And it clears [appliedPreset]: from the moment the order
     * moves, what is on screen is no longer that group, exactly as ticking a
     * row makes it no longer that group.
     */
    fun moveChosen(from: Int, to: Int) {
        val keys = chosenItems.map { it.key }
        if (from !in keys.indices || to !in keys.indices || from == to) return
        val next = keys.toMutableList()
        next.add(to, next.removeAt(from))
        appliedOrder = next
        appliedPreset = null
    }

    /** How many of the scanned rows name something the module drives. */
    val commandable = rows.count { it.commandable }
    // A UDS catalogue is polled: the packets below are GMLAN's `2C`/`AA`, which a
    // VW group or Porsche engine does not have.
    val canStream = catalogue?.uds != true &&
        selected.isNotEmpty() &&
        chosenParameters.size == selected.size &&
        settings.catalogueModule.isNotEmpty()
    // Rounds, not one plan. Five packets is the module's fast configuration —
    // 96 Hz each against 51 Hz for seven — so a selection larger than ten
    // identifiers is cycled through it rather than spilling into the polled
    // overflow, which on a five-minute drive gave the DPF pressure 82 readings
    // against the accelerator's 14 897. See Stream.rotate.
    val streamPlan = if (!canStream) null else Stream.rotate(
        moduleAddress,
        chosenParameters,
        // Seven either way now. The packet count was never what the module
        // limited -- see Stream.STREAM_BYTES -- so rotation and no rotation
        // differ in how many rounds come out, not in how wide one round is.
        Stream.LAST_PACKET - Stream.FIRST_PACKET + 1,
        if (settings.streamMultiFrame) Stream.MAX_IDENTIFIERS else Stream.SAFE_IDENTIFIERS,
        alwaysOn = chosenItems.filter { it.key in alwaysOn }.map { it.parameter.pid }.toSet(),
    )

    // The stored profile for this module, if this car has one.
    //
    // With the car in front of you, ask it who it is and remember that. Without
    // it, the last car this app met.
    //
    // The VIN is the key to everything a scan found, and the VIN only ever
    // comes from the car — so until it was remembered, a phone on a table knew
    // nothing about a vehicle it had spent ten minutes scanning in the cold.
    // That was the whole of what stood between this screen and being useful at
    // a desk: not the values, which obviously need the car, but the list of
    // what is worth recording, which does not.
    LaunchedEffect(settings.catalogueModule, Session.state) {
        val vin = if (Session.state == Session.State.CHANNEL_OPEN) {
            withContext(Dispatchers.IO) { Session.guarded { Session.diagnostics.vin() } }
                .orEmpty()
                .also { if (it.isNotBlank()) profiles.lastVin = it }
        } else {
            profiles.lastVin
        }
        profileVin = vin
        answered = profiles.answered(vin, moduleAddress)
        widths = profiles.widths(vin, moduleAddress)
    }

    // A UDS module names its own variant (F19E, read by Identify). When the
    // catalogue has a variant of that name, take it, as the factory tool does,
    // instead of leaving a list of thirty look-alikes to choose from. Only when
    // nothing was chosen by hand.
    LaunchedEffect(catalogue, settings.catalogueModule, Session.vehicle) {
        val c = catalogue ?: return@LaunchedEffect
        if (!c.uds || settings.catalogueModule.isEmpty() || settings.catalogueVariant.isNotEmpty()) {
            return@LaunchedEffect
        }
        val found = detected[settings.catalogueModule]
            ?: c.variantForOdx(settings.catalogueModule, Session.vehicle?.odx)
        if (found != null) {
            settings.catalogueVariant = found
            // What forget() does; it is declared further down.
            selected.clear()
            rows = emptyList()
        }
    }

    /** Ask the module which of its catalogue identifiers it has. Blocking. */
    fun profileNow() {
        probing = true
        try {
            Session.guarded {
                val vin = Session.diagnostics.vin().orEmpty()
                profileVin = vin
                val c = catalogue ?: return@guarded
                // Ask the way the catalogue numbers things. See Catalogue.uds.
                if (c.uds) Session.diagnostics.uds = true
                val address = addressFor(settings.catalogueModule)
                val all = c.parametersFor(settings.catalogueModule, settings.catalogueVariant)
                val shared = all.mapNotNull { it.packed }
                if (shared.isNotEmpty()) {
                    val found = Session.diagnostics.probeWhole(shared, address) { done, total ->
                        probeDone = done
                        probeTotal = total
                    }
                    profiles.save(vin, address, shared.map { it.id }.toSet(), found)
                    answered = found.keys
                    widths = found
                    // With no variant chosen, what it answered says which it is.
                    if (settings.catalogueVariant.isEmpty()) {
                        c.bestFit(c.variantsOf(settings.catalogueModule), found)?.let {
                            settings.catalogueVariant = it.name
                        }
                    }
                    return@guarded
                }
                val pool = all.filter { it.pid in 0..0xffff }
                val ids = pool.map { it.pid }.distinct()
                probeTotal = ids.size
                val found = Session.diagnostics.probe(
                    ids = ids,
                    module = address,
                    onProgress = { done, total -> probeDone = done; probeTotal = total },
                    widths = c.widthsOf(pool),
                )
                profiles.save(vin, address, ids.toSet(), found)
                answered = found.keys
                widths = found
            }
        } finally {
            probing = false
            probeDone = 0
        }
    }

    fun profileCar() {
        thread { profileNow() }
    }

    /**
     * The same for a catalogue whose modules do not name themselves. Blocking.
     *
     * Hyundai, Kia, PSA, Mitsubishi and the rest that come as a pack. With no
     * model chosen the car is recognised by which modules it has and what they
     * answer. Models that share all of that are level; the first is taken, and
     * the note names the others, whose values are the same ones. See Fitting.
     */
    fun detectPacked(c: Catalogue, d: Diagnostics) {
        // Recognising the model and then its modules asks some things twice.
        val there = HashMap<Int, Boolean>()
        val answers = HashMap<Pair<Int, Int>, Int?>()
        val isThere = { address: Int -> there.getOrPut(address) { d.isThere(address) } }
        val ask = { p: Packed, address: Int ->
            val k = address to p.id
            if (k !in answers) {
                answers[k] = d.readWhole(p.request, address, timeoutMs = 600)?.let { it.size - p.header }
            }
            answers[k]
        }
        val progress = { done: Int, total: Int -> detectDone = done; detectTotal = total }
        val fitting = Fitting(c)
        var model = settings.catalogueModel.takeIf { it in c.models }.orEmpty()
        var others = emptyList<String>()
        if (model.isEmpty()) {
            val guesses = fitting.guess(isThere, ask, Fitting.yearOf(Session.vehicle?.vin), progress)
            if (guesses.isEmpty()) {
                detectNote = context.getString(R.string.live_detect_silent)
                return
            }
            val level = guesses.filter { it.score == guesses.first().score }.map { it.model }
            model = level.first()
            others = level.drop(1)
            settings.catalogueModel = model
        }
        val result = fitting.find(model, Fitting.ENGINES, isThere, ask, progress)
        val found = result.modules
        Session.modulesPresent = result.present
        detected = found
        val done = context.getString(R.string.live_detect_done, result.present.size, found.size)
        detectNote = if (others.isEmpty()) {
            done
        } else {
            val named = others.take(4).joinToString(", ") + if (others.size > 4) "…" else ""
            done + " " + context.getString(R.string.live_detect_level, model, named)
        }
        val pick = Fitting.ENGINES.filter { it in result.present }.firstNotNullOfOrNull { address ->
            found.keys.firstOrNull { address in c.addressesByModule[it].orEmpty() }
        } ?: found.keys.firstOrNull() ?: return
        settings.catalogueModule = pick
        settings.catalogueVariant = found.getValue(pick)
        answered = profiles.answered(profileVin, addressFor(pick))
        widths = profiles.widths(profileVin, addressFor(pick))
    }

    /**
     * Find which of the catalogue's modules this car has, and in which variant.
     * Blocking.
     *
     * A UDS module names its own ODX description when asked `22 F19E`, so the
     * sweep is one short question per address of the model's modules. The
     * model comes from the list when one is chosen, otherwise from the VIN's
     * type code (see Catalogue.modelsForVin), otherwise from whichever model
     * the engine's own name belongs to. With no model at all only the
     * powertrain range is swept. The engine, when found, becomes the module on
     * screen with its variant, which is what lets Scan start from nothing.
     */
    fun detectNow() {
        val c = catalogue ?: return
        detecting = true
        detectNote = null
        try {
            Session.guarded {
                val d = Session.diagnostics
                if (c.uds) d.uds = true
                val vehicle = Session.vehicle ?: d.identify().also { Session.vehicle = it }
                if (c.uds) d.uds = true
                if (c.pack != null) {
                    detectPacked(c, d)
                    return@guarded
                }
                val engineOdx = vehicle.odx
                var model = settings.catalogueModel.takeIf { it in c.models }.orEmpty()
                if (model.isEmpty() && c.models.isNotEmpty()) {
                    val byVin = c.modelsForVin(vehicle.vin)
                    val byEngine = c.models.filter { c.locate(engineOdx, Diagnostics.ENGINE, it) != null }
                    model = byVin.firstOrNull { it in byEngine }
                        ?: byVin.singleOrNull()
                        ?: byEngine.singleOrNull()
                        ?: ""
                    if (model.isNotEmpty()) settings.catalogueModel = model
                }
                val addresses = if (model.isEmpty()) {
                    (0x7E0..0x7E7).toList()
                } else {
                    // The gateway's modules too, which answer on their request
                    // + 0x6A: Sm3Client.listen opens the channel to them.
                    c.namedModules.filter { c.modelOf(it) == model }
                        .flatMap { c.addressesByModule[it].orEmpty() }
                        .filter { it in 0x700..0x7E7 && it != Diagnostics.FUNCTIONAL }
                        .distinct()
                        .sorted()
                }
                detectTotal = addresses.size
                val present = ArrayList<Int>()
                val found = LinkedHashMap<String, String>()
                for ((i, address) in addresses.withIndex()) {
                    detectDone = i
                    val odx = if (address == Diagnostics.ENGINE && engineOdx != null) {
                        engineOdx
                    } else {
                        d.readDataByIdentifier(0xF19E, address, timeoutMs = 250)
                            ?.let { Identifiers.text(it) }
                    }
                    if (odx == null) {
                        // There, but with no name of its own to give.
                        if (d.isThere(address)) present.add(address)
                        continue
                    }
                    present.add(address)
                    c.locate(odx, address, model)?.let { (module, variant) -> found[module] = variant }
                }
                Session.modulesPresent = present
                detected = found
                detectNote = context.getString(R.string.live_detect_done, present.size, found.size)
                val pick = found.keys.firstOrNull { Diagnostics.ENGINE in c.addressesByModule[it].orEmpty() }
                    ?: found.keys.firstOrNull()
                if (pick != null) {
                    settings.catalogueModule = pick
                    settings.catalogueVariant = found.getValue(pick)
                    answered = profiles.answered(profileVin, addressFor(pick))
                    widths = profiles.widths(profileVin, addressFor(pick))
                }
            }
        } finally {
            detecting = false
            detectDone = 0; detectTotal = 0
        }
    }

    fun rebuildNow() {
        busy = true
        presetNote = null
        val linked = Session.state == Session.State.CHANNEL_OPEN
        run {
            // Guarded: asking the car what it supports is a socket
            // conversation, and a link that goes mid-question must end the
            // rebuild, not the app. With no link nothing in here touches the
            // socket, and the wrapper costs nothing.
            try {
                Session.guarded {
                    // Which standard PIDs this car advertises is four short
                    // requests, and it does not change between one day and the
                    // next, so it is worth keeping. With no link that memory is
                    // the only answer there is — and it is a good one, because
                    // it is what this very car said when it was asked.
                    val supported = if (linked) {
                        Session.diagnostics.supportedPids()
                            .also { if (it.isNotEmpty()) profiles.saveSupported(profileVin, it) }
                    } else {
                        profiles.supported(profileVin).orEmpty()
                    }
                    val standard = com.varuna.opendash.obd.Pids.standard.filter { it.id in supported }
                    val c = catalogue
                    rows = if (c == null) {
                        standard.map { Item.Standard(it) }
                    } else {
                        // A catalogue renames and rescales the same identifiers, and
                        // adds the two-byte ones the vehicle never advertises. The
                        // standard list stays, so nothing is lost by turning it on.
                        //
                        // The module is what makes it usable. A brand catalogue is
                        // every configuration the marque ever shipped — 21 382
                        // parameters for Opel — and one vehicle is a fraction of
                        // them: the four modules that answer on this car account
                        // for 5 941, the engine alone for 4 080, and one variant of
                        // the engine for a few hundred. Without a module chosen
                        // this listed all 21 382, which is not a list, it is a
                        // reason to close the screen.
                        val module = settings.catalogueModule
                        val all = if (module.isEmpty()) emptyList() else {
                            c.parametersFor(module, settings.catalogueVariant)
                        }
                        val known = answered
                        val kept = if (keepToCar && known != null) c.keptTo(all, known) else all
                        // Of the rows sharing an identifier, only the ones as
                        // wide as the module's own answer. Picking a two-byte
                        // row where the car sends one byte — or the reverse —
                        // applies a scale built for the other width, and reads
                        // an accelerator pedal at 798 %.
                        val byWidth =
                            if (widths.isEmpty()) kept
                            else kept.filter { p -> widths[p.pid]?.let { p.fits(it) } ?: true }
                        val pool = monitor.requestable(byWidth)

                        val byPid = pool.groupBy { it.pid }
                        val named = standard.map { pid ->
                            // Not on a UDS catalogue: there 0x000C is a data
                            // identifier, not the mode 01 PID it shares a number with.
                            (if (c.uds) null else byPid[pid.id]?.firstOrNull())
                                ?.let { Item.FromCatalogue(it, certain = true) }
                                ?: Item.Standard(pid)
                        }
                        // Everything else the module has, and "everything"
                        // has to mean it. This used to be `pid > 0xff`, which
                        // quietly dropped every catalogue row whose identifier
                        // happens to collide with a standard OBD PID — because
                        // those were represented by `named` above, which takes
                        // the FIRST catalogue row at that identifier and not
                        // necessarily the one a profile asked for.
                        //
                        // A catalogue lists several rows per identifier and only
                        // one belongs to a given car, so "the first one" is a
                        // coin toss. When it came up wrong the row simply was not
                        // in the list, and a profile naming it selected nothing —
                        // silently, because a profile already drops rows the
                        // catalogue does not have.
                        //
                        // It cost the seven that matter most: 0x0010 the air
                        // mass, 0x0023 the real rail pressure, 0x002C and 0x002D
                        // the EGR target and its error, 0x000F, 0x000D, 0x002F.
                        // Forty asked for, thirty-three recorded.
                        val taken = named.filterIsInstance<Item.FromCatalogue>()
                            .map { it.parameter.rowKey }
                            .toSet()
                        val extra = pool
                            .filter { it.rowKey !in taken }
                            .map { Item.FromCatalogue(it, certain = c.uds || it.pid <= 0xff) }
                        named + extra
                    }
                }
                // The list is the screen now, so there is nothing to fold away:
                // once there is something to look at, the sheet closes itself.
                if (rows.isNotEmpty()) showSetup = false
            } finally {
                busy = false
            }
        }
    }

    fun rebuild() {
        busy = true
        thread { rebuildNow() }
    }

    /**
     * Scan from nothing on a UDS catalogue: find the modules when none is
     * chosen, ask the engine what it has when that was never asked, then
     * build the list. Select the plugin, press Scan, start.
     */
    fun scan() {
        val c = catalogue
        val linked = Session.state == Session.State.CHANNEL_OPEN
        if (c == null || !c.uds || !linked) {
            rebuild()
            return
        }
        busy = true
        thread {
            try {
                // Also when the module on screen is an engine that is not this
                // one: the engine named itself (F19E) and none of the chosen
                // module's variants carries that name, which is what picking
                // DME modules one by one until something answered looks like.
                val module = settings.catalogueModule
                val odx = Session.vehicle?.odx
                val wrongEngine = odx != null &&
                    Diagnostics.ENGINE in c.addressesByModule[module].orEmpty() &&
                    c.variantForOdx(module, odx) == null
                if (module.isEmpty() || module !in c.namedModules || wrongEngine) {
                    settings.catalogueModule = ""
                    settings.catalogueVariant = ""
                    detectNow()
                }
                if (settings.catalogueModule.isNotEmpty() && answered == null) profileNow()
            } finally {
                rebuildNow()
            }
        }
    }

    /** Throw away the list and the selection: the module they described changed. */
    fun forget() {
        selected.clear()
        rows = emptyList()
        appliedPreset = null
        appliedOrder = emptyList()
        alwaysOn = emptySet()
        presetNote = null
    }

    // While a run is going, the screen stays on if this screen is what is being
    // looked at. The session no longer depends on it — LiveService holds the
    // link up with the screen off — but a screen that blanks while somebody is
    // reading a gauge is its own problem.
    val view = LocalView.current
    DisposableEffect(monitor.isRunning) {
        view.keepScreenOn = monitor.isRunning
        onDispose { view.keepScreenOn = false }
    }

    fun start() {
        monitor.reset()
        // In the group's order when there is one: on a UDS module the order
        // decides which identifiers share a `22` of eight, so a group that
        // puts a setpoint beside its actual value gets them read together.
        val rank = appliedOrder.withIndex().associate { (i, k) -> k to i }
        val chosen = rows.filter { it.key in selected.keys }.sortedBy { rank[it.key] ?: Int.MAX_VALUE }
        val plan = streamPlan
        if (streaming && plan != null && !plan.isEmpty) {
            monitor.startStream(plan, record, "live", settings.streamDwellMs.toLong())
        } else {
            monitor.start(targetsFor(monitor, chosen, moduleAddress, catalogue?.uds == true), record, "live")
        }
    }

    // ── telemetry: the rows out, a selection in ───────────────────────────
    //
    // What can be streamed is offered to whoever is connected, by the same row
    // keys a preset uses, with the identifier the samples carry. A selection
    // sent back is applied the way a preset is: it replaces what is ticked, its
    // order becomes the packet layout, and a run in progress is stopped and
    // declared again with it -- a couple of seconds of nothing, which is what
    // changing the selection by hand costs too. See data/Telemetry.kt.
    LaunchedEffect(rows, settings.catalogueModule) {
        Telemetry.offer(
            settings.catalogueModule,
            rows.map { item ->
                val id = when (item) {
                    is Item.FromCatalogue -> item.parameter.identifierText
                    is Item.Standard -> item.pid.identifier
                }
                Telemetry.Row(item.key, item.name, id, item.unit)
            },
        )
    }
    var remote by remember { mutableStateOf<Pair<Int, Telemetry.Command>?>(null) }
    var pendingStart by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        var n = 0
        Telemetry.onCommand = { c -> remote = (++n) to c }
        onDispose { Telemetry.onCommand = null }
    }
    // A client may name a row by its key or, more conveniently, by the
    // identifier it sees in the samples ("0x000C", "PID 0D"). An identifier
    // that several rows share picks the first, in the screen's order.
    fun resolve(names: List<String>): List<String> {
        val byKey = rows.associateBy { it.key }
        return names.mapNotNull { name ->
            byKey[name]?.key ?: rows.firstOrNull { item ->
                val id = when (item) {
                    is Item.FromCatalogue -> item.parameter.identifierText
                    is Item.Standard -> item.pid.identifier
                }
                id.equals(name, ignoreCase = true)
            }?.key
        }.distinct()
    }
    LaunchedEffect(remote) {
        val command = remote?.second ?: return@LaunchedEffect
        fun apply(keys: List<String>, always: Set<String>, start: Boolean, preset: String?) {
            val was = monitor.isRunning
            if (was) monitor.stop()
            selected.clear()
            for (k in keys) selected[k] = Unit
            appliedOrder = keys
            appliedPreset = preset
            alwaysOn = always
            pendingStart = start || was
        }
        when (command) {
            is Telemetry.Command.Select ->
                apply(resolve(command.keys), resolve(command.always).toSet(), command.start, null)
            is Telemetry.Command.Preset -> {
                val present = rows.map { it.key }.toSet()
                val keys = presetKeys(command.name)
                    .filter { it in present }
                apply(keys, presets.always(settings.catalogueModule, command.name), command.start, command.name)
            }
            is Telemetry.Command.Start -> pendingStart = true
            is Telemetry.Command.Stop -> { pendingStart = false; monitor.stop() }
        }
    }
    LaunchedEffect(pendingStart, monitor.isRunning, streamPlan) {
        if (!pendingStart || monitor.isRunning) return@LaunchedEffect
        if (selected.isEmpty() || Session.state != Session.State.CHANNEL_OPEN) {
            pendingStart = false
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) { monitor.awaitStopped(STOP_WAIT_MS) }
        pendingStart = false
        start()
    }

    // ── the screen: a header, and one thing under it ──────────────────────
    Column(modifier = Modifier.fillMaxSize()) {
        LiveHeader(
            // Only a module of the catalogue on screen: the choice is kept
            // per catalogue, and with none loaded there is none.
            module = settings.catalogueModule.takeIf { catalogue?.namedModules?.contains(it) == true }.orEmpty(),
            selectedCount = selected.size,
            totalCount = rows.size,
            appliedPreset = appliedPreset,
            monitor = monitor,
            busy = busy,
            canStart = selected.isNotEmpty() && Session.state == Session.State.CHANNEL_OPEN,
            // Building the list is not a conversation with the car when there
            // is a scan on file for it. Reading values needs the link; deciding
            // what to read does not, and deciding what to read is the part
            // worth doing indoors.
            canScan = !busy && !monitor.isRunning &&
                (Session.state == Session.State.CHANNEL_OPEN || answered != null),
            hasRows = rows.isNotEmpty(),
            onScan = { scan() },
            onStart = { start() },
            onStop = { monitor.stop() },
            onSetup = { showSetup = true },
            onOptions = { showOptions = true },
            onActuators = { showActuators = true },
        )

        Box(modifier = Modifier.weight(1f)) {
            when {
                monitor.isRunning -> WatchList(rows, selected.keys, monitor, settings)
                rows.isEmpty() -> Column(
                    modifier = Modifier.fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 24.dp),
                ) {
                    Hint(stringResource(R.string.live_empty))
                    if (settings.catalogueModule.isEmpty() && installed.isNotEmpty()) {
                        Button(
                            onClick = { showSetup = true },
                            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                        ) { Text(stringResource(R.string.live_setup)) }
                    }
                }
                else -> PickList(
                    rows = rows,
                    selected = selected,
                    filter = filter,
                    onFilter = { filter = it },
                    onlySelected = onlySelected,
                    onOnlySelected = { onlySelected = !onlySelected },
                    onlyCommandable = onlyCommandable,
                    onOnlyCommandable = { onlyCommandable = !onlyCommandable },
                    commandable = commandable,
                    presetNames = presetNames,
                    appliedPreset = appliedPreset,
                    presetNote = presetNote,
                    canName = selected.isNotEmpty() && settings.catalogueModule.isNotEmpty(),
                    onGroups = { showPresets = true },
                    onName = { naming = true },
                    onClear = {
                        selected.clear()
                        appliedPreset = null
                        appliedOrder = emptyList()
                        presetNote = null
                    },
                    onToggleRow = { key, on ->
                        if (on) selected[key] = Unit else selected.remove(key)
                        appliedPreset = null
                        appliedOrder = emptyList()
                    },
                )
            }
        }
    }

    // ── the sheets ────────────────────────────────────────────────────────
    if (showSetup) {
        ModalBottomSheet(
            onDismissRequest = { showSetup = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Section(stringResource(R.string.live_setup), first = true)
                if (installed.isEmpty()) {
                    Hint(stringResource(R.string.catalogues_none))
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = catalogue == null,
                            enabled = !monitor.isRunning,
                            onClick = { settings.switchCatalogue(catalogue?.brand, null); Session.use(null); forget() },
                            label = { Text(stringResource(R.string.live_catalogue_off)) },
                        )
                        installed.forEach { brand ->
                            FilterChip(
                                selected = catalogue?.brand == brand,
                                enabled = !monitor.isRunning && !loading,
                                onClick = {
                                    // Off the main thread: a VW group catalogue
                                    // takes seconds, and that was a frozen app.
                                    loading = true
                                    val language = settings.catalogueLanguage
                                    thread {
                                        val next = runCatching { plugins.load(brand, language) }.getOrNull()
                                        view.post {
                                            settings.switchCatalogue(catalogue?.brand, brand)
                                            Session.use(next)
                                            forget()
                                            loading = false
                                        }
                                    }
                                },
                                label = { Text(brand) },
                            )
                        }
                    }
                    if (loading) Hint(stringResource(R.string.state_working))
                    catalogue?.let { c ->
                        // Module first, variant second. A brand catalogue is every
                        // configuration the marque ever shipped, and offered as one
                        // flat list of variant names it is 221 entries of things
                        // like "Amplifier - NGI" with no way to tell which of them
                        // has anything to do with this car. Grouped by module it is
                        // a dozen readable names, and the ones this car answered on
                        // come first.
                        val present = Session.modulesPresent
                        // The model first, where the catalogue names models:
                        // PIWIS is 3 000 modules across fourteen ranges, and
                        // the Cayenne 92A alone is fifty-one of them.
                        if (c.models.isNotEmpty()) {
                            val allModels = stringResource(R.string.live_model_all)
                            Combo(
                                label = stringResource(R.string.live_model),
                                value = settings.catalogueModel.takeIf { it in c.models }.orEmpty(),
                                options = listOf("") + c.models,
                                render = { if (it.isEmpty()) allModels else it },
                                onSelect = {
                                    settings.catalogueModel = it
                                    if (it.isNotEmpty() && c.modelOf(settings.catalogueModule) != it) {
                                        settings.catalogueModule = ""
                                        settings.catalogueVariant = ""
                                        forget()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (c.uds) {
                            OutlinedButton(
                                enabled = !detecting && !probing && !busy && !monitor.isRunning &&
                                    Session.state == Session.State.CHANNEL_OPEN,
                                onClick = { thread { detectNow(); if (settings.catalogueModule.isNotEmpty()) forget() } },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    if (detecting && detectTotal == 0) {
                                        stringResource(R.string.state_working)
                                    } else if (detecting) {
                                        stringResource(R.string.live_detect_busy, detectDone + 1, detectTotal)
                                    } else {
                                        stringResource(R.string.live_detect)
                                    }
                                )
                            }
                            Hint(detectNote ?: stringResource(R.string.live_detect_hint))
                        }
                        val model = settings.catalogueModel.takeIf { it in c.models }.orEmpty()
                        val modules = remember(c, present, model, detected) {
                            c.namedModules.filter { model.isEmpty() || c.modelOf(it) == model }.sortedWith(
                                compareByDescending<String> { it in detected }
                                    .thenByDescending { name ->
                                        c.addressesByModule[name].orEmpty().any { it in present }
                                    }.thenBy { it }
                            )
                        }
                        if (modules.isNotEmpty()) {
                            val here = stringResource(R.string.live_module_here)
                            val noModule = stringResource(
                                if (c.uds) R.string.live_module_auto else R.string.live_module_none,
                            )
                            Combo(
                                label = stringResource(R.string.live_module),
                                value = settings.catalogueModule.takeIf { it in modules }.orEmpty(),
                                // Empty first: on a UDS catalogue that is "let
                                // Scan find it", which is what Scan now does with
                                // no module chosen.
                                options = listOf("") + modules,
                                render = { name ->
                                    if (name.isEmpty()) return@Combo noModule
                                    // Without a name of its own a module is known by
                                    // what it answered, and what shares its address
                                    // is mostly the other engines' version of it.
                                    val byAddress = c.pack == null || detected.isEmpty()
                                    val onThisCar = name in detected ||
                                        byAddress && c.addressesByModule[name].orEmpty().any { it in present }
                                    (if (model.isEmpty()) name else c.shortName(name)) +
                                        (if (onThisCar) "  $here" else "")
                                },
                                onSelect = {
                                    settings.catalogueModule = it
                                    settings.catalogueVariant = detected[it].orEmpty()
                                    forget()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        val module = settings.catalogueModule.takeIf { it in modules }.orEmpty()
                        val variants = remember(c, module) { c.variantsOf(module) }
                        if (variants.size > 1) {
                            val allVariants = stringResource(R.string.live_variant_all)
                            val whole = remember(c, module) { c.parametersFor(module).size }
                            Combo(
                                label = stringResource(R.string.live_variant),
                                value = settings.catalogueVariant,
                                options = listOf("") + variants.map { it.name },
                                render = { name ->
                                    if (name.isEmpty()) {
                                        "$allVariants  ($whole)"
                                    } else {
                                        // The module name is repeated at the front
                                        // of every one of its variants; saying it
                                        // twice on one screen helps nobody.
                                        name.removePrefix(module).trim(' ', '-') + "  (" +
                                            (variants.firstOrNull { it.name == name }?.size ?: 0) + ")"
                                    }
                                },
                                onSelect = {
                                    settings.catalogueVariant = it
                                    forget()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Hint(stringResource(R.string.live_variant_hint))
                        }
                        if (module.isEmpty()) {
                            Hint(stringResource(R.string.live_module_hint))
                        } else {
                            val pool = remember(c, module, settings.catalogueVariant) {
                                c.parametersFor(module, settings.catalogueVariant)
                            }
                            val askable =
                                remember(pool) { pool.count { it.requestable } }
                            if (askable < pool.size) {
                                Hint(stringResource(R.string.live_coverage, askable, pool.size - askable))
                            }
                            // How much the car's own answers actually cut, as
                            // both numbers. On its own a count of what is kept
                            // says nothing: 204 is either a filter working or a
                            // filter throwing away most of what this module has,
                            // and there is no telling which without the total.
                            val kept = remember(pool, answered) {
                                answered?.let { known ->
                                    c.keptTo(pool, known).count { it.requestable }
                                }
                            }
                            // Asking the car which of them it has. The catalogue
                            // cannot say, so this is the only honest filter there
                            // is — and it is affordable because a module refuses
                            // politely: 7F 22 31 comes back in tens of
                            // milliseconds, not as a timeout.
                            OutlinedButton(
                                enabled = !probing && !busy && !monitor.isRunning &&
                                    Session.state == Session.State.CHANNEL_OPEN,
                                onClick = { profileCar() },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    if (probing) {
                                        stringResource(R.string.live_profile_busy, probeDone, probeTotal)
                                    } else {
                                        stringResource(R.string.live_profile)
                                    }
                                )
                            }
                            answered?.let { known ->
                                Toggle(
                                    checked = keepToCar,
                                    enabled = !monitor.isRunning,
                                    onChange = { keepToCar = it },
                                    label = stringResource(
                                        R.string.live_profile_only, kept ?: known.size, askable,
                                    ),
                                )
                            }
                            if (answered == null) {
                                Hint(
                                    stringResource(
                                        if (c.pack == null) R.string.live_profile_hint
                                        else R.string.live_profile_packed_hint,
                                    ),
                                )
                            }

                            // What some other car of this kind answered, if the
                            // catalogue publishes it. This is what turns the
                            // screen from useless-without-the-car into
                            // useful-at-a-desk: the slow part of using this is
                            // deciding what to watch, and that decision needs a
                            // list, not a link.
                            val known = remember(c.brand, plugins.revision, moduleAddress) {
                                runCatching {
                                    CarProfile.parse(plugins.vehiclesOf(c.brand).orEmpty())
                                        .filter { it.module == moduleAddress }
                                }.getOrDefault(emptyList())
                            }
                            if (known.isNotEmpty()) {
                                Section(stringResource(R.string.live_known))
                                known.forEach { record ->
                                    OutlinedButton(
                                        enabled = !probing && !busy && !monitor.isRunning,
                                        onClick = {
                                            profiles.adopt(record)
                                            profileVin = record.label
                                            answered = record.answered.keys
                                            widths = record.answered
                                            forget()
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            if (profileVin == record.label) {
                                                stringResource(
                                                    R.string.live_known_taken_on, record.label,
                                                )
                                            } else {
                                                stringResource(R.string.live_known_use, record.label)
                                            }
                                        )
                                    }
                                    Hint(
                                        stringResource(
                                            R.string.live_known_taken,
                                            java.text.DateFormat.getDateInstance()
                                                .format(java.util.Date(record.taken)),
                                            record.answered.size,
                                        )
                                    )
                                }
                                Hint(stringResource(R.string.live_known_hint))
                            }
                        }
                    }
                }
                Button(
                    // Offered with no link when there is a scan on file, the
                    // car's own or one taken on from the catalogue. Building
                    // the list is not a conversation; reading values is.
                    enabled = !busy && !monitor.isRunning &&
                        (Session.state == Session.State.CHANNEL_OPEN || answered != null),
                    onClick = { scan() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when {
                            busy -> stringResource(R.string.state_working)
                            rows.isEmpty() -> stringResource(R.string.live_scan)
                            else -> stringResource(R.string.live_rescan)
                        }
                    )
                }
            }
        }
    }

    if (showLayout) {
        LayoutSheet(
            rotation = streamPlan,
            chosen = chosenParameters,
            dwellMs = settings.streamDwellMs,
            pinned = chosenItems.filter { it.key in alwaysOn }.map { it.parameter.pid }.toSet(),
            onMove = { from, to -> moveChosen(from, to) },
            onPin = { parameter ->
                val key = chosenItems.firstOrNull { it.parameter.pid == parameter.pid }?.key
                if (key != null) {
                    alwaysOn = if (key in alwaysOn) alwaysOn - key else alwaysOn + key
                    appliedPreset = null
                }
            },
            onDismiss = { showLayout = false },
        )
    }

    if (showOptions) {
        ModalBottomSheet(
            onDismissRequest = { showOptions = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Section(stringResource(R.string.live_options), first = true)
                Toggle(
                    checked = record,
                    enabled = !monitor.isRunning,
                    onChange = { record = it },
                    label = stringResource(R.string.live_record),
                )
                // Only offered when every chosen row is a catalogue parameter of
                // one module. A standard OBD PID is addressed to whoever answers
                // rather than to one module, so it has no packet to belong to.
                Toggle(
                    checked = streaming && canStream,
                    enabled = !monitor.isRunning && canStream,
                    onChange = { streaming = it },
                    label = stringResource(R.string.live_stream),
                )
                // Where a recording is designed rather than merely chosen.
                // Offered whenever there is a plan to look at, and it is the
                // only place the order can be changed.
                OutlinedButton(
                    enabled = !monitor.isRunning && streamPlan != null && !streamPlan.isEmpty,
                    onClick = { showOptions = false; showLayout = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.live_layout_open))
                }
                if (!canStream && selected.isNotEmpty()) {
                    // A switch that will not move and does not say why is worse
                    // than no switch. There are only two reasons it can refuse.
                    val standard = selected.size - chosenParameters.size
                    Hint(
                        if (settings.catalogueModule.isEmpty()) {
                            stringResource(R.string.live_stream_needs_module)
                        } else {
                            stringResource(R.string.live_stream_has_standard, standard)
                        }
                    )
                }
                if (canStream && streaming) {
                    Hint(stringResource(R.string.live_stream_hint))
                    val rounds = streamPlan?.rounds?.size ?: 1
                    if (rounds > 1) {
                        Hint(
                            stringResource(
                                R.string.live_stream_rounds,
                                rounds,
                                streamPlan?.perRound ?: 0,
                                settings.streamDwellMs / 1000.0,
                                rounds * (settings.streamDwellMs + Monitor.SWITCH_MS) / 1000.0,
                            )
                        )
                    }
                    // Said rather than swallowed: what did not fit in the
                    // packets is polled, which is slower, and a row moving once
                    // a second next to one moving a hundred times a second
                    // needs explaining before it is noticed.
                    val left = streamPlan?.leftOut?.size ?: 0
                    if (left > 0) Hint(stringResource(R.string.live_stream_left_out, left))
                }

                Toggle(
                    checked = settings.streamMultiFrame,
                    enabled = !monitor.isRunning,
                    onChange = { settings.streamMultiFrame = it },
                    label = stringResource(R.string.live_multiframe),
                )
                Hint(stringResource(R.string.live_multiframe_hint))

                Text(
                    stringResource(R.string.live_chart_limit, settings.chartCount),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = settings.chartCount.toFloat(),
                    onValueChange = { settings.chartCount = it.toInt().coerceIn(0, 12) },
                    valueRange = 0f..12f,
                    steps = 11,
                )

                // The actuation panel: what the padlocks mean, and the one
                // command this app knows how to send.
                if (commandable > 0) {
                    Section(stringResource(R.string.settings_advanced))
                    if (!Actuation.unlocked) {
                        Hint(stringResource(R.string.live_commandable_locked, commandable))
                    } else {
                        Hint(stringResource(R.string.live_commandable_unlocked, commandable))
                        OutlinedButton(
                            enabled = !releasing && Session.state == Session.State.CHANNEL_OPEN,
                            onClick = {
                                releasing = true
                                releaseNote = null
                                thread {
                                    val ok = Session.guarded {
                                        Session.diagnostics.releaseControl(moduleAddress)
                                    }
                                    releaseNote = when (ok) {
                                        true -> R.string.live_release_done
                                        false -> R.string.live_release_refused
                                        null -> R.string.live_release_failed
                                    }
                                    releasing = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.live_release)) }
                        releaseNote?.let { Hint(stringResource(it)) }
                    }
                }
            }
        }
    }

    // ── the dialogs ───────────────────────────────────────────────────────
    if (naming) {
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(stringResource(R.string.live_preset_save)) },
            text = {
                OutlinedTextField(
                    value = presetName,
                    onValueChange = { presetName = it },
                    label = { Text(stringResource(R.string.live_preset_name)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = presetName.isNotBlank(),
                    onClick = {
                        presets.save(
                            settings.catalogueModule,
                            presetName.trim(),
                            // In the order the list shows them, not the order a
                            // hash map happens to hold them: a saved group has
                            // to come back the same next time.
                            rows.filter { it.key in selected.keys }.map { it.key },
                            alwaysOn.filter { it in selected.keys }.toSet(),
                        )
                        presetRevision++
                        presetName = ""
                        naming = false
                    },
                ) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = {
                TextButton(onClick = { naming = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showPresets) {
        AlertDialog(
            onDismissRequest = { showPresets = false },
            title = { Text(stringResource(R.string.live_presets_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (presetNames.isEmpty()) Hint(stringResource(R.string.live_presets_empty))
                    // One group a row, its whole name on as many lines as it
                    // needs: "A17DTJ …" cut off after a word told nobody which
                    // of the Astra's groups it was until it had been applied.
                    for ((i, name) in presetNames.withIndex()) {
                        if (i > 0) HorizontalDivider()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                        // Replaces the selection rather than adding
                                        // to it: a preset is what you meant to
                                        // watch, not an addition to whatever was
                                        // left ticked from last time. Rows the
                                        // catalogue no longer has are dropped.
                                        val present = rows.map { it.key }.toSet()
                                        val keys = presetKeys(name)
                                        selected.clear()
                                        for (k in keys) if (k in present) selected[k] = Unit
                                        // Said out loud, because the quiet version
                                        // of this is a group that selects nothing:
                                        // a profile written against one variant
                                        // names rows another variant does not have,
                                        // and silence looks like a broken button.
                                        presetNote = context.getString(
                                            R.string.live_preset_applied, selected.size, keys.size,
                                        )
                                        appliedPreset = name
                                        appliedOrder = keys
                                        alwaysOn = presets.always(settings.catalogueModule, name)
                                        showPresets = false
                                }
                                .padding(vertical = 10.dp),
                        ) {
                            if (name == appliedPreset) {
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(16.dp).padding(end = 4.dp),
                                )
                            }
                            Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = {
                                val text = presets.export(settings.catalogueModule, name)
                                val clip =
                                    context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                clip.setPrimaryClip(
                                    android.content.ClipData.newPlainText("opendash preset", text)
                                )
                            }) { Text(stringResource(R.string.action_export)) }
                            TextButton(onClick = {
                                presets.forget(settings.catalogueModule, name)
                                if (appliedPreset == name) appliedPreset = null
                                presetRevision++
                            }) { Text(stringResource(R.string.action_forget)) }
                        }
                    }

                    // The two ways one gets here, in the body rather than the
                    // dialog's own button row: three buttons down there is one
                    // more than fits a phone held upright, and the two that get
                    // squeezed out are the ones that bring anything in.
                    //
                    // From the catalogue, if it publishes any. A brand ships its
                    // own profiles.txt, so the selections somebody already
                    // worked out for a car arrive with the parameters instead of
                    // being rebuilt through a search box. Also offered from the
                    // catalogues screen, which is reachable without the car.
                    val fromCatalogue = catalogue?.brand?.let { plugins.profilesOf(it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (fromCatalogue != null) {
                            TextButton(onClick = {
                                val taken = presets.importAll(fromCatalogue)
                                presetRevision++
                                presetNote = context.getString(
                                    R.string.live_presets_imported, taken.size,
                                )
                            }) { Text(stringResource(R.string.live_presets_catalogue)) }
                        }
                        // Paste one in. A preset is plain text by design, so it
                        // travels in a message, a note or a repository as easily
                        // as between two phones.
                        TextButton(onClick = {
                            val clip =
                                context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                            val text =
                                clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            val name = text?.let { presets.import(it) }
                            presetRevision++
                            presetNote = context.getString(
                                R.string.live_presets_imported, if (name == null) 0 else 1,
                            )
                        }) { Text(stringResource(R.string.action_import)) }
                    }
                    presetNote?.let { Hint(it) }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPresets = false }) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }
}

/**
 * Two lines that are always there: where you are, and the one button.
 *
 * Kept short whatever the state. The screen underneath is the work, and a
 * header that grows is a header that eats it.
 */
@Composable
private fun LiveHeader(
    module: String,
    selectedCount: Int,
    totalCount: Int,
    appliedPreset: String?,
    monitor: Monitor,
    busy: Boolean,
    canStart: Boolean,
    canScan: Boolean,
    hasRows: Boolean,
    onScan: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSetup: () -> Unit,
    onOptions: () -> Unit,
    onActuators: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
    ) {
        // Two rows, not one. On a phone held upright one row was the module's
        // name squeezed between four icons and a button, and what got squeezed
        // to nothing was the name -- the one thing that says which module the
        // whole screen is about. Now it has the width to itself, and tapping
        // it opens the setup where it is chosen.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !monitor.isRunning, onClick = onSetup)
                .padding(end = 8.dp),
        ) {
            Text(
                module.ifEmpty { stringResource(R.string.live_no_module) },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // The second line is whatever matters most right now: while a
            // run is going that is the rate and which round is live, and
            // before it starts it is what has been picked.
            val detail = if (monitor.isRunning) {
                buildString {
                    append(stringResource(R.string.live_rate, monitor.rate, monitor.frameRate))
                    if (monitor.rounds > 1) {
                        append(" · ")
                        append(stringResource(R.string.live_round, monitor.round + 1, monitor.rounds))
                    }
                    monitor.recordingName?.let {
                        append(" · ")
                        append(stringResource(R.string.live_recording, monitor.recordedRows, it))
                    }
                    if (monitor.marks > 0) {
                        append(" · ")
                        append(stringResource(R.string.live_marks, monitor.marks))
                    }
                }
            } else if (hasRows) {
                (appliedPreset?.let { "$it · " } ?: "") +
                    stringResource(R.string.live_selected, selectedCount, totalCount)
            } else {
                stringResource(R.string.live_not_scanned)
            }
            Text(
                detail,
                style = MaterialTheme.typography.labelMedium,
                color = if (monitor.isRunning) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            IconButton(enabled = !monitor.isRunning, onClick = onSetup) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.live_setup),
                )
            }
            IconButton(onClick = onOptions) {
                Icon(
                    Icons.Filled.Tune,
                    contentDescription = stringResource(R.string.live_options),
                )
            }
            // Actuators live behind their own button, not among the options:
            // they are a different kind of thing, and each has its own gate.
            // Offered while running too: that is how a command is watched
            // landing.
            IconButton(onClick = onActuators) {
                Icon(
                    Icons.Filled.SettingsRemote,
                    contentDescription = stringResource(R.string.act_title),
                )
            }
            // One tap to find this moment again in the file afterwards.
            if (monitor.isRunning && monitor.isRecording) {
                IconButton(onClick = { monitor.mark() }) {
                    Icon(
                        Icons.Filled.Flag,
                        contentDescription = stringResource(R.string.live_mark),
                    )
                }
            }
            // One button, and what it does follows the state. Scan when there
            // is nothing to watch, Start when there is, Stop while it runs.
            when {
                monitor.isRunning -> OutlinedButton(onClick = onStop) {
                    Text(stringResource(R.string.action_stop))
                }
                !hasRows -> Button(enabled = canScan, onClick = onScan) {
                    Text(
                        if (busy) stringResource(R.string.state_working)
                        else stringResource(R.string.live_scan)
                    )
                }
                else -> Button(enabled = canStart, onClick = onStart) {
                    Text(stringResource(R.string.action_start))
                }
            }
        }
        ErrorLine(monitor.lastError)
    }
}


/** What a run looks like: charts first, then every selected row as a number. */
@Composable
private fun WatchList(
    rows: List<Item>,
    selected: Set<String>,
    monitor: Monitor,
    settings: Settings,
) {
    val watched = rows.filter { it.key in selected }
    val charted = watched.take(settings.chartCount)
    LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        items(charted, key = { "chart:" + it.key }) { row ->
            val series = monitor.series[row.key]
            if (series != null && series.size > 1) {
                // Two charts titled the same thing, one at 102 and one at
                // 128, is not a reading anybody can use.
                val title = if (row.certain) row.name else row.name + "  " + row.identifier
                ParameterChart(title, row.unit, series, monitor.tick, stateOf = row::stateOf)
            }
        }
        items(watched, key = { "value:" + it.key }) { row -> ValueRow(row, monitor) }
    }
}

/**
 * Choosing what to watch: a search field that stays put, the filters, the list.
 *
 * A selection is built through a search box, and a search box shows what
 * matches rather than what is picked: with a few hundred rows there is no way
 * to look at the dozen already ticked without remembering all twelve names
 * first. Hence the Selected filter, and hence groups.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickList(
    rows: List<Item>,
    selected: Map<String, Unit>,
    filter: String,
    onFilter: (String) -> Unit,
    onlySelected: Boolean,
    onOnlySelected: () -> Unit,
    onlyCommandable: Boolean,
    onOnlyCommandable: () -> Unit,
    commandable: Int,
    presetNames: List<String>,
    appliedPreset: String?,
    presetNote: String?,
    canName: Boolean,
    onGroups: () -> Unit,
    onName: () -> Unit,
    onClear: () -> Unit,
    onToggleRow: (String, Boolean) -> Unit,
) {
    val visible = when {
        onlySelected -> rows.filter { it.key in selected.keys }
        // The outputs, and the module's own scoreboard for them. The
        // scoreboard is the half that says whether a request would be
        // taken at all, so filtering to actuators without it shows the
        // levers and hides the interlocks.
        onlyCommandable -> rows.filter { it.commandable || it.controlStatus }
        filter.isBlank() -> rows
        else -> rows.filter { it.name.contains(filter, ignoreCase = true) }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        // Fixed above the list, not scrolled with it. Scrolled, the search
        // field goes away the moment you use it and comes back only by
        // scrolling all the way up — through a few hundred rows.
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedTextField(
                value = filter,
                onValueChange = onFilter,
                label = { Text(stringResource(R.string.live_search)) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            // Wrapping, not a Row. Four chips do not fit the width of a
            // phone held upright, and a Row does not wrap: it clips, so
            // the fourth one was a sliver at the edge with no way to
            // reach it. Which four they are changes with the module, so
            // there is no arrangement that always fits.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = onlySelected,
                    onClick = onOnlySelected,
                    enabled = selected.isNotEmpty(),
                    label = { Text(stringResource(R.string.live_only_selected, selected.size)) },
                )
                // Named when one is applied, counted when none is.
                // "Groups (3)" next to a screen full of ticked rows
                // says how many groups exist and nothing about whether
                // what is on screen came from one of them — which is
                // the only thing anybody wants to know from that chip.
                FilterChip(
                    selected = appliedPreset != null,
                    onClick = onGroups,
                    leadingIcon = if (appliedPreset == null) null else ({
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }),
                    label = {
                        Text(
                            appliedPreset ?: stringResource(R.string.live_presets, presetNames.size),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
                if (canName) {
                    AssistChip(
                        onClick = onName,
                        label = { Text(stringResource(R.string.live_preset_save)) },
                    )
                }
                // Only offered when there are any. On a standard OBD
                // list there are none, and a chip reading "Actuators
                // (0)" is a worse answer than no chip.
                if (commandable > 0) {
                    FilterChip(
                        selected = onlyCommandable,
                        onClick = onOnlyCommandable,
                        label = { Text(stringResource(R.string.live_only_commandable, commandable)) },
                    )
                }
                if (selected.isNotEmpty()) {
                    AssistChip(
                        onClick = onClear,
                        label = { Text(stringResource(R.string.live_clear_selection)) },
                    )
                }
            }
            if (onlyCommandable) Hint(stringResource(R.string.live_only_commandable_hint))
            presetNote?.let { Hint(it) }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        ) {
            items(visible, key = { "pick:" + it.key }) { row ->
                PickRow(row, row.key in selected.keys) { on -> onToggleRow(row.key, on) }
            }
        }
    }
}

/**
 * One line of the selection list.
 *
 * Two-byte identifiers are marked, because they are an educated request rather
 * than a certainty: the vehicle advertises its mode 01 support and says nothing
 * about the rest, so those may simply not answer.
 */
@Composable
private fun PickRow(row: Item, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        // The whole line, not only its box: this is done by the car, with a thumb.
        modifier = Modifier.fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        // The padlock marks a row the module drives rather than only reports.
        // It is shown whether or not actuation is unlocked, because the useful
        // half of it is knowing which of four thousand rows those are: "what
        // can this car be told to do" is a question the list can answer on its
        // own, sitting in the house with the car outside.
        if (row.commandable) {
            Icon(
                if (Actuation.unlocked) Icons.Filled.LockOpen else Icons.Filled.Lock,
                contentDescription = stringResource(R.string.live_commandable),
                modifier = Modifier.size(16.dp).padding(end = 2.dp),
                tint = if (Actuation.unlocked) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                row.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!row.certain) {
                Text(
                    row.identifier,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            row.unit,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ValueRow(row: Item, monitor: Monitor) {
    val value = monitor.values[row.key]
    val quiet = monitor.silent[row.key] == true
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The identifier under the name, for the same reason the picker shows
        // it: a marque catalogue names the same thing once per engine variant,
        // each reading its own identifier with its own scaling. Watch two of
        // them and without this they are two identical rows disagreeing with
        // each other — 102 °C against 128 °C, both called Exhaust Gas
        // Temperature Sensor 1.
        Column(modifier = Modifier.weight(1f)) {
            Text(
                row.name,
                style = MaterialTheme.typography.bodyMedium,
                color = if (quiet) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!row.certain) {
                Text(
                    row.identifier,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            when {
                quiet -> "—"
                value == null -> "…"
                // A bit is on or off. Printed as 1.00 next to an empty unit it
                // reads like a measurement nobody could put a unit to, which is
                // exactly how it reads on screen today.
                row.stateOf(value) != null -> row.stateOf(value).orEmpty()
                row.isFlag -> if (value != 0.0) stringResource(R.string.live_on)
                else stringResource(R.string.live_off)
                else -> String.format(Locale.ROOT, "%.2f", value)
            },
            style = ValueStyle,
            color = if (quiet) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.primary,
        )
        if (!row.isFlag) {
            Text(
                " " + row.unit,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Something that can be watched, from either source. */
private sealed class Item {
    abstract val key: String
    abstract val name: String
    abstract val unit: String

    /** True when the vehicle itself said it supports this. */
    abstract val certain: Boolean
    abstract val identifier: String

    /** A single bit of a packed byte: on or off, not a quantity. */
    open val isFlag: Boolean get() = false

    /** What [value] is called, when it is a state with a name. */
    open fun stateOf(value: Double): String? = null

    /** Names something the module drives rather than only measures. */
    open val commandable: Boolean get() = false

    /** Part of the module's own device-control scoreboard. See [Actuation]. */
    open val controlStatus: Boolean get() = false

    class Standard(val pid: com.varuna.opendash.obd.Pid) : Item() {
        override val key = pid.key
        override val name = pid.name
        override val unit = pid.unit
        override val certain = true
        override val identifier = pid.identifier
    }

    class FromCatalogue(
        val parameter: Catalogue.Parameter,
        override val certain: Boolean,
    ) : Item() {
        // The signature, not the key. A list keyed by the catalogue key repeats
        // itself — 641 repeats in this car's engine list, one of them thirty-
        // seven times — and a LazyColumn handed a key it has already seen
        // throws, which takes the app down a second or two after the scan
        // finishes. It also meant ticking one row ticked all its namesakes,
        // since the selection is held by this same key.
        override val key = parameter.rowKey
        override val name = parameter.name
        override val unit = parameter.unit
        override val identifier =
            if (parameter.packed != null) parameter.identifierText
            else String.format(Locale.ROOT, "0x%04X · service 0x22", parameter.pid)
        override fun stateOf(value: Double) = parameter.stateOf(value)
        override val isFlag = parameter.isFlag
        override val commandable = Actuation.isCommandable(parameter.name)
        override val controlStatus = Actuation.isControlStatus(parameter.pid)
    }
}

/**
 * [module] is where the catalogue parameters are asked: they belong to one
 * module, and asking the engine about a body module parameter gets silence.
 * The standard OBD list is unaffected, being addressed functionally.
 */
/**
 * A group's row keys, as rows of the list on screen.
 *
 * A row key starts with the row's name, and names are translated: a group a
 * catalogue publishes in English names `cat:A415_Crankshaft speed|4923|…`,
 * which a Spanish list calls something else. So a key that is not on screen
 * as it stands is matched on the rest of it — identifier, width, formula and
 * unit — and taken only when exactly one row fits, so that a guess between
 * two rows of one identifier is never made.
 */
private fun matchPresetKeys(keys: List<String>, rows: List<Item>): List<String> {
    val present = rows.map { it.key }.toSet()
    fun tail(key: String) = key.substringAfter('|', "")
    val byTail = rows.map { it.key }.filter { it.startsWith("cat:") }.groupBy { tail(it) }
    return keys.map { k ->
        if (k in present || !k.startsWith("cat:")) k
        else byTail[tail(k)]?.singleOrNull() ?: k
    }
}

private fun targetsFor(monitor: Monitor, rows: List<Item>, module: Int, uds: Boolean): List<Monitor.Target> {
    val standard = rows.filterIsInstance<Item.Standard>().map { it.pid }
    val catalogue = rows.filterIsInstance<Item.FromCatalogue>().map { it.parameter }
    return monitor.targetsFor(standard) + monitor.targetsForCatalogue(catalogue, module, uds)
}

/**
 * A switch with its caption, on a line of its own.
 *
 * The caption takes the leftover width and wraps rather than being clipped, so
 * a switch is never left standing there captioning itself.
 */
@Composable
private fun Toggle(
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    label: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    ) {
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * The packet layout, and the one place the order can be changed.
 *
 * ## Why a screen for this at all
 *
 * Because the order is not cosmetic. Two identifiers next to each other land in
 * the same packet, a packet arrives in **one CAN frame**, and one frame is one
 * instant. So the air mass and its target sitting together means they can be
 * compared; the same two split across packets — worse, across rounds — means
 * they were never measured at the same time, and every conclusion drawn from
 * comparing them is an artefact of the layout.
 *
 * That was worked out on paper for the first long drive, by hand, in a script.
 * It belongs here: the thing being designed is visible, and the arithmetic that
 * decides whether it fits is done by the same code that will declare it.
 *
 * ## What it shows
 *
 * Every round, every packet inside it, and every parameter reading from each
 * packet — with the bytes used out of the seven a packet holds. A packet with
 * room left is a packet that could carry one more thing at no cost at all,
 * which is the single most useful number on the screen and is invisible
 * anywhere else.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LayoutSheet(
    rotation: Stream.Rotation?,
    chosen: List<Catalogue.Parameter>,
    dwellMs: Int,
    pinned: Set<Int>,
    onMove: (from: Int, to: Int) -> Unit,
    onPin: (Catalogue.Parameter) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Section(stringResource(R.string.live_layout), first = true)

            if (rotation == null || rotation.isEmpty) {
                Hint(stringResource(R.string.live_layout_none))
                return@Column
            }

            // The headline numbers, because they are the reason to look.
            val rounds = rotation.rounds.size
            val identifiers = rotation.rounds.sumOf { r -> r.packets.sumOf { it.identifiers.size } }
            Hint(
                stringResource(
                    R.string.live_layout_summary,
                    identifiers,
                    rotation.rounds.sumOf { it.packets.size },
                    rounds,
                )
            )
            if (rounds > 1) {
                // What rotation costs, said in seconds rather than left to be
                // discovered in the data. A parameter is dark between its
                // turns, and a transient in that gap is simply not recorded.
                val cycle = rounds * (dwellMs + Monitor.SWITCH_MS)
                Hint(
                    stringResource(
                        R.string.live_layout_gap,
                        (dwellMs / 1000.0).let { "%.1f".format(it) },
                        ((cycle - dwellMs) / 1000.0).let { "%.1f".format(it) },
                    )
                )
            }

            // Where each parameter sits, so a row can be named under its packet.
            val byIdentifier = chosen.groupBy { it.pid }
            var index = 0

            rotation.rounds.forEachIndexed { r, plan ->
                Section(stringResource(R.string.live_layout_round, r + 1, plan.packets.size))
                plan.packets.forEach { packet ->
                    Text(
                        stringResource(
                            R.string.live_layout_packet,
                            packet.number,
                            packet.identifiers.size,
                            packet.width,
                            Stream.PACKET_BYTES,
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    packet.identifiers.forEach { id ->
                        byIdentifier[id].orEmpty().forEach { parameter ->
                            val at = index++
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(parameter.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        parameter.identifierText + "  ·  " +
                                            stringResource(R.string.live_layout_bytes, parameter.bytes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                // Up and down rather than drag. A drag inside a
                                // scrolling sheet fights the scroll, and the
                                // move that matters here is one place at a
                                // time: putting a value next to its target.
                                // In every round, or taking its turn. The
                                // padlock-free version of the same idea as the
                                // order: what is on screen has to be what will
                                // be declared.
                                IconButton(onClick = { onPin(parameter) }) {
                                    Icon(
                                        if (pinned.contains(parameter.pid)) Icons.Filled.PushPin
                                        else Icons.Outlined.PushPin,
                                        contentDescription = stringResource(R.string.live_layout_pin),
                                        tint = if (pinned.contains(parameter.pid)) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                IconButton(
                                    enabled = at > 0,
                                    onClick = { onMove(at, at - 1) },
                                ) {
                                    Icon(
                                        Icons.Filled.KeyboardArrowUp,
                                        contentDescription = stringResource(R.string.live_layout_up),
                                    )
                                }
                                IconButton(
                                    enabled = at < chosen.size - 1,
                                    onClick = { onMove(at, at + 1) },
                                ) {
                                    Icon(
                                        Icons.Filled.KeyboardArrowDown,
                                        contentDescription = stringResource(R.string.live_layout_down),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (rotation.leftOut.isNotEmpty()) {
                Section(stringResource(R.string.live_layout_left_out, rotation.leftOut.size))
                Hint(stringResource(R.string.live_layout_left_out_hint))
                rotation.leftOut.forEach {
                    Text(
                        it.name + "  " + it.identifierText,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Hint(stringResource(R.string.live_layout_hint))
        }
    }
}

/** How long a remote restart waits for the previous run to stop its packets. */
private const val STOP_WAIT_MS = 5_000L
