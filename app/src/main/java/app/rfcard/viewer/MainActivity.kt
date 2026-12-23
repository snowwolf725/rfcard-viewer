package app.rfcard.viewer

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.rfcard.viewer.core.CardKind
import app.rfcard.viewer.core.FatImage
import app.rfcard.viewer.core.ComboKind
import app.rfcard.viewer.core.LegacyCard
import app.rfcard.viewer.core.ModernCard
import app.rfcard.viewer.core.PhonePaths
import app.rfcard.viewer.core.RfCard
import app.rfcard.viewer.core.Scan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { ViewerScreen() }
            }
        }
    }
}

private sealed interface LoadState {
    data class Loading(val step: String) : LoadState
    data class Failed(val message: String) : LoadState
    data class Ready(
        val cards: List<RfCard>,
        val activeId: String?,
        val note: String?,
    ) : LoadState
}

@Composable
private fun ViewerScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<LoadState>(LoadState.Loading(context.getString(R.string.starting))) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var detailOpen by remember { mutableStateOf(false) }

    fun loadFromPhone() {
        state = LoadState.Loading(context.getString(R.string.checking_root))
        scope.launch {
            state = try {
                withContext(Dispatchers.IO) { detectFromPhone(context) { step ->
                    scope.launch { if (state is LoadState.Loading) state = LoadState.Loading(step) }
                } }
            } catch (e: Exception) {
                LoadState.Failed(e.message ?: e.javaClass.simpleName)
            }
            (state as? LoadState.Ready)?.let { selectedId = it.activeId ?: it.cards.firstOrNull()?.id }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        state = LoadState.Loading(context.getString(R.string.parsing_import))
        scope.launch {
            state = try {
                withContext(Dispatchers.IO) { importCards(context, uris) }
            } catch (e: Exception) {
                LoadState.Failed(e.message ?: e.javaClass.simpleName)
            }
            (state as? LoadState.Ready)?.let { selectedId = it.cards.firstOrNull()?.id }
        }
    }

    val imageImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        state = LoadState.Loading(context.getString(R.string.parsing_img))
        scope.launch {
            state = try {
                withContext(Dispatchers.IO) { importImage(context, uri) }
            } catch (e: Exception) {
                LoadState.Failed(e.message ?: e.javaClass.simpleName)
            }
            (state as? LoadState.Ready)?.let { selectedId = it.cards.firstOrNull()?.id }
        }
    }

    LaunchedEffect(Unit) { loadFromPhone() }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        if (!detailOpen) {
            Text("RF Card Viewer", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.app_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
        }

        when (val s = state) {
            is LoadState.Loading -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator()
                Text(s.step)
            }
            is LoadState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.detect_failed), style = MaterialTheme.typography.titleMedium)
                Text(s.message)
                Text(
                    stringResource(R.string.detect_failed_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { loadFromPhone() }) { Text(stringResource(R.string.retry)) }
                    OutlinedButton(onClick = { importer.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_mbn)) }
                    OutlinedButton(onClick = { imageImporter.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_img)) }
                }
            }
            is LoadState.Ready -> ReadyContent(
                ready = s,
                selectedId = selectedId,
                onSelect = { selectedId = it },
                onReload = { loadFromPhone() },
                onImport = { importer.launch(arrayOf("*/*")) },
                onImportImg = { imageImporter.launch(arrayOf("*/*")) },
                onDetailChange = { detailOpen = it },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadyContent(
    ready: LoadState.Ready,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onReload: () -> Unit,
    onImport: () -> Unit,
    onImportImg: () -> Unit = {},
    onDetailChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // null = home page (card list); a card id = that card's detail page.
    var detailId by remember(ready) { mutableStateOf<String?>(null) }
    LaunchedEffect(detailId) { onDetailChange(detailId != null) }
    val detail = ready.cards.firstOrNull { it.id == detailId }

    if (detail != null) {
        androidx.activity.compose.BackHandler { detailId = null }
        CardDetail(
            card = detail,
            isActive = detail.id == ready.activeId,
            onBack = { detailId = null },
            modifier = modifier,
        )
        return
    }

    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ready.activeId != null) {
            Text(stringResource(R.string.active_card, ready.activeId), style = MaterialTheme.typography.titleMedium)
        } else {
            Text(stringResource(R.string.active_unknown), style = MaterialTheme.typography.titleMedium)
        }
        ready.note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onImport) { Text(stringResource(R.string.import_mbn)) }
            OutlinedButton(onClick = onImportImg) { Text(stringResource(R.string.import_img)) }
        }

        Text(stringResource(R.string.all_cards, ready.cards.size), style = MaterialTheme.typography.titleSmall)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(ready.cards, key = { it.id }) { c ->
                Card(Modifier.fillMaxWidth().clickable {
                    onSelect(c.id)
                    detailId = c.id
                }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row {
                            Text(
                                c.id + if (c.id == ready.activeId) stringResource(R.string.active_badge) else "",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text("›", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            stringResource(
                                R.string.counts,
                                stringResource(if (c.kind == CardKind.LEGACY) R.string.legacy_card else R.string.modern_card),
                                c.count(ComboKind.LTE), c.count(ComboKind.ENDC), c.count(ComboKind.NRCA),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardDetail(
    card: RfCard,
    isActive: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var kind by remember(card.id) {
        mutableStateOf(
            when {
                card.count(ComboKind.LTE) > 0 -> ComboKind.LTE
                card.count(ComboKind.ENDC) > 0 -> ComboKind.ENDC
                else -> ComboKind.NRCA
            }
        )
    }
    var query by remember(card.id) { mutableStateOf("") }
    var expanded by remember(card.id, kind) { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onBack) { Text(stringResource(R.string.back_home)) }
        }
        Text(
            card.id + if (isActive) stringResource(R.string.active_badge) else "",
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            stringResource(
                R.string.counts,
                stringResource(if (card.kind == CardKind.LEGACY) R.string.legacy_card else R.string.modern_card),
                card.count(ComboKind.LTE), card.count(ComboKind.ENDC), card.count(ComboKind.NRCA),
            ),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(card.source, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant)

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (k in ComboKind.entries) {
                if (card.count(k) == 0) continue
                FilterChip(
                    selected = kind == k,
                    onClick = { kind = k },
                    label = { Text(stringResource(R.string.kind_counts, k.name, card.names(k).size, card.count(k))) },
                )
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.search_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        val names = card.names(kind).filter { query.isBlank() || it.contains(query.trim(), ignoreCase = true) }
        Text(stringResource(R.string.showing, names.size),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(names, key = { it }) { name ->
                val variants = card.variants(name).filter { it.kind == kind }
                Card(Modifier.fillMaxWidth().clickable { expanded = if (expanded == name) null else name }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row {
                            Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Text("${variants.size} variant", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (expanded == name) {
                            for (v in variants) {
                                Text(v.detail, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ── Loading ──────────────────────────────────────────────────────────────────

/** Root auto-detection: list card files, parse them, ask the modem which card is active. */
private fun detectFromPhone(context: android.content.Context, step: (String) -> Unit): LoadState.Ready {
    step(context.getString(R.string.checking_root))
    if (!hasRoot()) throw IllegalStateException(context.getString(R.string.no_root))

    step(context.getString(R.string.listing_cards))
    // Both locations are always scanned: modern mcfg cards and legacy SM8650 .so cards.
    val (modernPaths, legacyPaths) = listCardPaths()
    if (modernPaths.isEmpty() && legacyPaths.isEmpty()) {
        throw IllegalStateException(context.getString(R.string.no_cards))
    }

    step(context.getString(R.string.reading_files, modernPaths.size + legacyPaths.size))
    val cards = parseModernFiles(readCardFiles(modernPaths)) +
        parseLegacyFiles(readCardFiles(legacyPaths))
    if (cards.isEmpty()) throw IllegalStateException(context.getString(R.string.unparseable))

    step(context.getString(R.string.reading_scan))
    var note: String? = null
    var activeId: String? = null
    var resultCards = cards
    try {
        ModemHelper.open(context).use { helper ->
            val scan = helper.read(Scan.PATH)
            val number = scan?.let { Scan.activeCardNumber(it) }
            if (number == null) {
                note = context.getString(R.string.scan_missing)
            } else {
                // The scan names a bare number; it may match a modern id, a legacy id, or both.
                val modernId = Scan.modernId(number).takeIf { id -> cards.any { it.id == id } }
                val legacyId = Scan.legacyId(number).takeIf { id -> cards.any { it.id == id } }
                activeId = legacyId ?: modernId
                if (modernId != null && legacyId != null) {
                    note = context.getString(R.string.scan_ambiguous, number, modernId, legacyId)
                }
                if (activeId == null) {
                    note = context.getString(R.string.scan_no_file, number)
                } else if (cards.first { it.id == activeId }.kind == CardKind.MODERN) {
                    // An EFS override pair, when present, is what the modem actually uses.
                    val res = helper.read(PhonePaths.efsResPath(activeId!!))
                    val cmnSize = helper.stat(PhonePaths.efsCmnPath(activeId!!))
                    if (res != null && cmnSize != null) {
                        val override = ModernCard.parseEfsRes(activeId!!, res, "modem EFS override ${PhonePaths.efsResPath(activeId!!)}")
                        resultCards = cards.map { if (it.id == activeId) override else it }
                        note = context.getString(R.string.efs_override, PhonePaths.efsResPath(activeId!!))
                    }
                }
            }
        }
    } catch (e: Exception) {
        note = context.getString(R.string.scan_failed, e.message ?: "")
    }
    return LoadState.Ready(resultCards.sortedBy { it.id }, activeId, note)
}

private fun parseModernFiles(files: Map<String, ByteArray>): List<RfCard> {
    // One id may have several versioned files; the modem uses the one that declares combos.
    val byId = files.entries.groupBy { PhonePaths.modernIdOf(it.key) }
    return byId.mapNotNull { (id, entries) ->
        if (id == null) return@mapNotNull null
        entries.mapNotNull { (path, bytes) ->
            runCatching { ModernCard.parse(id, bytes, path) }.getOrNull()
        }.maxWithOrNull(
            compareBy<RfCard> { it.combos.size }
                .thenBy { PhonePaths.modernVersionOf(it.source).orEmpty() }
        )
    }
}

private fun parseLegacyFiles(files: Map<String, ByteArray>): List<RfCard> =
    files.entries.mapNotNull { (path, bytes) ->
        val id = PhonePaths.legacyIdOf(path) ?: return@mapNotNull null
        runCatching { LegacyCard.parse(id, bytes, path) }.getOrNull()
    }

/** No-root fallback: parse .mbn files the user picks. */
private fun importCards(context: android.content.Context, uris: List<Uri>): LoadState.Ready {
    val cards = ArrayList<RfCard>()
    val problems = ArrayList<String>()
    for (uri in uris) {
        val name = displayName(context, uri) ?: uri.lastPathSegment ?: "imported.mbn"
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null) {
            problems += context.getString(R.string.cannot_read, name)
            continue
        }
        val modernId = PhonePaths.modernIdOf(name)
        val legacyId = PhonePaths.legacyIdOf("/so/$name")
        val parsed = runCatching {
            when {
                ModernCard.looksLike(bytes) -> ModernCard.parse(modernId ?: name.removeSuffix(".mbn"), bytes, name)
                LegacyCard.looksLike(bytes) -> LegacyCard.parse(legacyId ?: name.removeSuffix(".mbn"), bytes, name)
                else -> throw IllegalArgumentException(context.getString(R.string.unknown_format))
            }
        }
        parsed.onSuccess { cards += it }
            .onFailure { problems += "$name: ${it.message}" }
    }
    if (cards.isEmpty()) throw IllegalStateException(problems.joinToString("\n").ifEmpty { context.getString(R.string.no_parseable_files) })
    return LoadState.Ready(
        cards.sortedBy { it.id },
        activeId = null,
        note = listOf(context.getString(R.string.import_note)).plus(problems).joinToString("\n"),
    )
}

/** No-root fallback: extract RF cards from a modem.img (FAT) the user picks. */
private fun importImage(context: android.content.Context, uri: Uri): LoadState.Ready {
    val pfd = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IllegalStateException(context.getString(R.string.cannot_read, "modem.img"))
    val files = pfd.use { descriptor ->
        val channel = java.io.FileInputStream(descriptor.fileDescriptor).channel
        val reader = object : FatImage.Reader {
            override val size: Long get() = channel.size()
            override fun readAt(offset: Long, length: Int): ByteArray {
                val buffer = java.nio.ByteBuffer.allocate(length)
                var read = 0
                while (read < length) {
                    val n = channel.read(buffer, offset + read)
                    if (n < 0) break
                    read += n
                }
                return buffer.array().copyOf(read)
            }
        }
        FatImage.extractCards(reader)
    }
    if (files.isEmpty()) throw IllegalStateException(context.getString(R.string.no_cards_in_img))
    val byPath = files.associate { it.path to it.bytes }
    val cards = parseModernFiles(byPath) + parseLegacyFiles(byPath)
    if (cards.isEmpty()) throw IllegalStateException(context.getString(R.string.unparseable))
    return LoadState.Ready(
        cards.sortedBy { it.id },
        activeId = null,
        note = context.getString(R.string.img_note),
    )
}

private fun displayName(context: android.content.Context, uri: Uri): String? {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) return cursor.getString(0)
    }
    return null
}
