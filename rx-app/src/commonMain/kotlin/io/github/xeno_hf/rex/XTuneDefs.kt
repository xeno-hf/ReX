package io.github.xeno_hf.rex

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import okio.Path.Companion.toPath
import io.github.xeno_hf.rex.res.R
import io.github.xeno_hf.rex.ui.Strings
import xb.container.ContainerDirs
import xb.container.DefinitionPack
import xb.container.KeyText
import xb.container.TuneContainer
import xb.container.XTuneImportException
import xb.container.XTunePackage

/**
 * 使用者自己的 XTune 安裝檔匯入的金鑰與定義檔（同 XB：App 不帶金鑰、不帶定義檔）。
 * 金鑰存在 [SecretStore]（Android Keystore／iOS Keychain），定義檔照原樣（加密的仍加密）放 App 私有資料夾。
 *
 * 有了這些，手機自己就能做調校包（不必先跟 XB 同步）：連網時用官方原廠檔當範本（[xb.container.TunePackFiles]），
 * 沒網路時用 XTune 的版型加上 ECU 讀到的 IO 設定；也能把讀回的調校存成 XTune／XB 打得開的加密調校檔。
 */
class XTuneDefs(private val platform: Platform, private val scope: CoroutineScope, private val log: (String) -> Unit) {
    class Summary(val definitions: Int, val keys: Boolean, val platforms: List<String>)

    private val dir: Path get() = Path(platform.filesDir, "xtune-definitions")
    private val okioDir get() = dir.toString().toPath()

    /** 上次的匯入沒收完：用之前每個檔案都確認打得開（[pack]）。重新匯入成功就清掉。 */
    @kotlin.concurrent.Volatile private var unfinished = false

    init {
        // 官方原廠檔與清單的快取放 App 私有資料夾
        if (ContainerDirs.configOverride == null) ContainerDirs.configOverride = Path(platform.filesDir, "xb").toString().toPath()
        // 上次匯入到一半 App 就結束的話，留下的安裝檔複本（上百 MB）在這裡清掉；包括舊版固定檔名的那一個
        runCatching { Fs.delete(importDir) }
        // 換定義檔換到一半 App 就結束的話，把原檔放回去、清掉暫存
        if (!runCatching { XTunePackage.recoverInterrupted(okioDir, privateFolder = true, keys = ::container) }.getOrDefault(false)) {
            unfinished = true
            log("An interrupted XTune import could not be finished; import the package again")
        }
        runCatching { Fs.delete(Path(platform.cacheDir, "xtune-import.xapk")) }
    }

    private val importDir: Path get() = Path(platform.cacheDir, "xtune-import")

    /** 選好的安裝檔要複製去的新路徑，每次都不同：兩次匯入不會覆寫或刪掉對方的。 */
    fun newImportFile(): Path = Path(importDir, kotlin.random.Random.nextLong().toULong().toString(16) + ".xapk")

    /**
     * 匯入（換金鑰與定義檔）跟使用它們的（開始調校的準備、QB 的準備）互斥：換到一半去讀，會拿到新舊混在一起的一套。
     * [users]＝正在用的有幾個。檢查與占位在同一把鎖下。
     */
    private val lock = SynchronizedObject()
    private var users = 0
    private val _importing = MutableStateFlow(false)
    /** 正在匯入（從選好檔、開始複製就算；畫面離開再回來也看得到）。 */
    val importing: StateFlow<Boolean> = _importing

    /** 上一次匯入的結果；[error]＝null 是成功。 */
    class ImportResult(val error: String?)
    private val _result = MutableStateFlow<ImportResult?>(null)
    /** 最近一次匯入的結果（開始新的一次時清掉）；留在這裡，離開那一頁再回來還看得到。 */
    val result: StateFlow<ImportResult?> = _result

    /** 要用匯入的金鑰與定義檔了；做完一定要叫 [endUse]。正在匯入就回 false（不能用，也不用叫 [endUse]）。 */
    fun beginUse(): Boolean = synchronized(lock) { if (_importing.value) false else { users++; true } }
    fun endUse() = synchronized(lock) { users-- }

    /** 占住「正在匯入」；不行就回原因（給使用者看），什麼都沒動。 */
    private fun beginImport(): String? = synchronized(lock) {
        when {
            _importing.value -> Strings.get(R.string.xt_err_already)
            users > 0 -> Strings.get(R.string.xt_err_in_use)
            else -> { _importing.value = true; null }
        }
    }

    /**
     * 使用者選好安裝檔了：複製（[copy]，寫到給它的路徑）、匯入、記下結果（[result]），整段在 App 層跑——離開那一頁、轉向都不會取消。
     * 從這一刻起就是「匯入中」。回 null＝開始了；不能開始（已經有一份在匯入、調校或 QB 正在用）就回原因，[copy] 不會被叫。
     */
    fun startImport(copy: suspend (dest: Path) -> Unit): String? {
        beginImport()?.let { return it }
        _result.value = null
        val file = newImportFile()
        scope.launch {
            try {
                val error = try { copy(file); importNow(file) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    e.message ?: e::class.simpleName ?: "import failed"
                }
                _result.value = ImportResult(error)
            } finally {
                runCatching { Fs.delete(file) } // 刪不掉不影響匯入結果（下次啟動再清）
                _importing.value = false
            }
        }
        return null
    }

    private val _summary = MutableStateFlow(summary())
    val summary: StateFlow<Summary> = _summary

    private fun summary(): Summary {
        val p = DefinitionPack(okioDir, ::container)
        return Summary(p.count, keys() != null, p.platforms.map { it.display })
    }

    private fun keys() = platform.secrets.get(SLOT)?.let(KeyText::fromFile)

    /** 解定義檔與調校檔用的容器；還沒匯入是 null。 */
    fun container(): TuneContainer? = keys()?.let { TuneContainer(it.key1, it.key2) }

    /** 匯入過、而且至少有一個平台的定義檔加刻度表才給。 */
    fun pack(): DefinitionPack? = if (keys() == null) null else DefinitionPack(okioDir, ::container).takeIf { it.complete && it.fits(every = unfinished) }

    /**
     * 匯入 [file]（使用者選的 XTune 安裝檔，已複製到 App 私有資料夾）：讀金鑰、用同一份安裝檔裡的加密檔解一次確認，
     * 再把定義檔寫進來。只讀檔案內容，不執行安裝檔裡的程式。回 null＝成功，否則原因。[file] 用完就刪。
     * 一次一個：已經有一份在匯入、或調校與 QB 的準備正在用定義檔，就不匯入（回原因）。
     */
    suspend fun import(file: Path): String? = try {
        beginImport() ?: try { importNow(file) } finally { _importing.value = false }
    } finally {
        // 沒開始、被取消的也要刪。刪不掉不影響匯入結果（下次啟動再清）
        runCatching { Fs.delete(file) }
    }

    private suspend fun importNow(file: Path): String? = withContext(Dispatchers.Default) {
        try {
            val r = XTunePackage.read(file.toString().toPath())
            // 定義檔整套準備好、要換上去之前才存金鑰：存不成（Keychain／Keystore 失敗）就什麼都不換；存好之後換檔失敗，金鑰也換回來
            val previous = platform.secrets.get(SLOT)
            var touched = false
            val n = try {
                XTunePackage.installDefinitions(r, okioDir, storedKeys = ::container, privateFolder = true) {
                    touched = true
                    if (!platform.secrets.put(KeyText.toFile(r.keys), SLOT)) throw XTuneImportException("The keys could not be stored on this phone; the definitions were not changed")
                }
            } catch (e: Exception) {
                // 存失敗也可能已經動到原本的（先寫再讀回確認）：一律放回去。原本就沒有（或讀不到）的不刪新的——舊定義檔沒有金鑰一樣不能用
                if (touched && previous != null && !runCatching { platform.secrets.put(previous, SLOT) }.getOrDefault(false))
                    throw XTuneImportException("The import failed and the old keys could not be put back (${e.message}); import the package again")
                throw e
            }
            unfinished = false
            _summary.value = summary()
            null.also { log("XTune import: $n definitions, keys verified") }
        } catch (e: XTuneImportException) {
            e.message ?: "import failed"
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.message ?: e::class.simpleName ?: "import failed"
        }
    }

    companion object {
        const val SLOT = "xtune_keys"
    }
}
