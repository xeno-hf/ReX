package io.github.xeno_hf.rex.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import rx.defs.AfrAxes
import rx.defs.AfrCells
import rx.defs.AfrLimits
import rx.session.MapDefs
import rx.session.SessionState
import io.github.xeno_hf.rex.KeyValueStore
import io.github.xeno_hf.rex.Repo
import io.github.xeno_hf.rex.SessionDir
import io.github.xeno_hf.rex.Target
import xb.calui.AfrCellsPage
import xb.calui.AfrLoad
import xb.calui.AfrRide
import xb.calui.CalText
import xb.link.AfrTables

/** 要看的紀錄：自己錄的（從檔案分段讀），或使用者選的檔案（已經在記憶體裡）。 */
internal class AfrSource(val name: String, private val path: Path?, private val bytes: (() -> ByteArray)?) {
    constructor(s: SessionDir) : this(s.dir.name, Path(s.dir, "decoded.loga"), null)

    fun read(check: () -> Unit): AfrLoad = AfrRide.load(name) { feed ->
        bytes?.invoke()?.let { b ->
            var at = 0
            while (at < b.size) { check(); val n = minOf(1 shl 16, b.size - at); feed(b, at, n); at += n }
        }
        path?.let { p ->
            SystemFileSystem.source(p).buffered().use { src ->
                val buf = ByteArray(1 shl 16)
                while (true) { check(); val n = src.readAtMostTo(buf, 0, buf.size); if (n <= 0) break; feed(buf, 0, n) }
            }
        }
    }

    companion object {
        /** 使用者選的檔案：`.loga`，或 XTune 分享的 ZIP／`.xbl`（取裡面的 loga）。解壓縮在 [read] 時才做。 */
        fun picked(repo: Repo, name: String?, bytes: ByteArray): AfrSource {
            val zip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
            return AfrSource(name ?: "loga", null) {
                if (!zip) bytes
                else {
                    val inner = try { repo.platform.unzipFirst(bytes) { it.endsWith(".loga", true) } }
                        // 壞掉、太大：照它的原因講，不說成「不是騎乘紀錄」
                        catch (e: IllegalArgumentException) { throw IllegalStateException(e.message ?: "Cannot read the ZIP file") }
                    inner?.second ?: throw IllegalArgumentException("no loga")
                }
            }
        }
    }
}

/**
 * 每格空燃比（畫面跟 XenoBrex 共用，見 [AfrCellsPage]）。只看紀錄，不改調校、不寫 ECU。
 * 軸：調校中用 ECU 讀回來的那一份；有油圖定義而且連著 ECU 就讀那幾張表的軸；都沒有就用內建預設軸。
 */
@Composable
internal fun AfrScreen(source: AfrSource, onBack: () -> Unit) {
    val repo = LocalRepo.current
    var load by remember(source) { mutableStateOf<AfrLoad>(AfrLoad.Loading(source.name)) }
    LaunchedEffect(source) { load = withContext(Dispatchers.Default) { source.read { ensureActive() } } }

    val rev by repo.tuning.revision.collectAsState()
    val tuning by repo.tuning.state.collectAsState()
    val state by repo.state.collectAsState()
    val defs by repo.mapDefs.collectAsState()
    val fromTune = remember(rev, tuning) { repo.tuning.work?.let { AfrTables.of(it.tune, it.readTables) }.orEmpty() }
    var fromEcu by remember { mutableStateOf<List<AfrAxes>>(emptyList()) }
    // 體驗模式不是真的 ECU，不讀
    val target by repo.target.collectAsState()
    val connected = state == SessionState.Streaming && target is Target.Ecu
    LaunchedEffect(connected, defs, fromTune.isEmpty()) {
        // 斷線、換了 ECU 或定義：上一次讀到的軸不能再用
        fromEcu = emptyList()
        val s = repo.session
        if (connected && fromTune.isEmpty() && s != null) repo.currentMapDefs()?.let { d ->
            val generation = s.generation
            val axes = readAxes(repo, d)
            if (repo.session === s && s.generation == generation) fromEcu = axes
        }
    }
    var limits by remember { mutableStateOf(savedLimits(repo.platform.kv)) }
    AfrCellsPage(
        load, fromTune.ifEmpty { fromEcu }, CalText.get("afr_from_ecu", calLangTag()), calLangTag(), rxCalColors(), limits,
        onLimits = { limits = it; saveLimits(repo.platform.kv, it) }, onBack = onBack,
    )
}

/** 油圖定義裡的燃油表與目標空燃比表的軸。動態軸要讀 ECU 上那張軸表的第 0 列（唯讀，同油圖頁）；讀不到的表略過。 */
private suspend fun readAxes(repo: Repo, defs: MapDefs): List<AfrAxes> {
    val rows = HashMap<Int, LongArray?>()
    suspend fun values(a: MapDefs.Axis?): FloatArray? {
        if (a is MapDefs.Axis.Dynamic && a.table !in rows) {
            val t = defs.axes[a.table] ?: return null
            rows[a.table] = repo.readMapRows(t.id, 1, t.cols, t.bytes).getOrNull()?.firstOrNull()
        }
        return a?.let { defs.axisValues(it) { id -> rows[id] } }
    }
    return AfrTables.CANDIDATES.mapNotNull { (axis, id) ->
        val t = defs.table(id)?.takeIf { it.scopeX == AfrCells.RPM_VAR && it.scopeY == axis.varId } ?: return@mapNotNull null
        AfrTables.axes(axis, values(t.x) ?: return@mapNotNull null, t.cols, values(t.y) ?: return@mapNotNull null, t.rows, t.id, t.name)
    }
}

private fun savedLimits(kv: KeyValueStore): AfrLimits {
    fun num(key: String) = kv.getString(key, null)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    return AfrLimits(num("afrLow"), num("afrHigh"), num("afrMinSeconds") ?: AfrLimits.DEFAULT_MIN_SECONDS)
}

private fun saveLimits(kv: KeyValueStore, l: AfrLimits) {
    kv.putString("afrLow", l.low?.toString())
    kv.putString("afrHigh", l.high?.toString())
    kv.putString("afrMinSeconds", l.minSeconds.toString())
}
