package io.github.xeno_hf.rex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import rx.protocol.CanId
import rx.protocol.Frame
import rx.protocol.FrameParser
import rx.protocol.Rpc
import rx.protocol.Sdo
import rx.protocol.monotonicNanos
import rx.session.EcuFinder
import rx.session.LogReplayTransport
import rx.session.Transport
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/** App 層測試用的平台：資料放暫存資料夾，設定與密碼放記憶體，連線由測試給。不連網路、不碰裝置。 */
class FakePlatform : Platform, AutoCloseable {
    val root: File = Files.createTempDirectory("rex-app-test").toFile()
    val prefs = ConcurrentHashMap<String, Any>()
    val passwords = ConcurrentHashMap<String, String>()

    override val kv = object : KeyValueStore {
        override fun getString(key: String, def: String?) = prefs[key] as String? ?: def
        override fun putString(key: String, value: String?) { if (value == null) prefs.remove(key) else prefs[key] = value }
        override fun getInt(key: String, def: Int) = prefs[key] as Int? ?: def
        override fun putInt(key: String, value: Int) { prefs[key] = value }
        override fun getBoolean(key: String, def: Boolean) = prefs[key] as Boolean? ?: def
        override fun putBoolean(key: String, value: Boolean) { prefs[key] = value }
    }
    /** 讀密碼保管之前先跑（可以停在這裡）。 */
    @Volatile var onSecretRead: (String) -> Unit = {}
    override val secrets = object : SecretStore {
        override fun get(slot: String): String? { onSecretRead(slot); return passwords[slot] }
        override fun put(value: String?, slot: String): Boolean { if (value.isNullOrEmpty()) passwords.remove(slot) else passwords[slot] = value; return true }
    }
    override val gps = object : PhoneGps {
        override val fix = MutableStateFlow<PhoneGps.Fix?>(null)
        override fun hasPermission() = true
        override fun start() {}
        override fun stop() {}
        override fun fresh(): PhoneGps.Fix? { writeFault?.let { throw it }; return null }
    }
    override val filesDir = Path(File(root, "files").path)
    override val cacheDir = Path(File(root, "cache").path)
    /** 換掉它就能讓錄製資料夾建不起來、讀不到。 */
    @Volatile var sessionsAt: () -> Path = { Path(File(root, "sessions").path) }
    override val sessionsRoot get() = sessionsAt()
    override val appVersion = "test"
    override val deviceName = "Test Phone"
    override val supportsNetworkBinding = false
    override val canDecryptControlFile = false
    override suspend fun controlFileFromBytes(bytes: ByteArray) = bytes.decodeToString()
    override fun builtinDemoLoga(): ByteArray? = null

    /** 接下來每次連線用的傳輸，用完就連不上。 */
    val links = ConcurrentLinkedQueue<Transport>()
    override suspend fun connectEcu(host: String, port: Int): Transport = links.poll() ?: throw rx.protocol.IOException("no link")
    override val ecuAp: StateFlow<String?> = MutableStateFlow(null)
    override fun ecuFinder(): EcuFinder = error("not used")

    /** 背景保活（Android 的前景服務）開與關的紀錄。 */
    val active = CopyOnWriteArrayList<Boolean>()
    override fun onSessionActive(active: Boolean) { this.active += active }
    @Volatile var keepAlive: () -> Boolean = { true }
    override fun backgroundKeepAliveActive() = keepAlive()
    override fun keepScreenOn(on: Boolean) {}
    override fun share(path: Path, mime: String, title: String) {}
    override fun unzipFirst(zip: ByteArray, nameFilter: (String) -> Boolean): Pair<String, ByteArray>? =
        java.util.zip.ZipInputStream(zip.inputStream()).use { z ->
            generateSequence { z.nextEntry }.firstOrNull { nameFilter(it.name) }?.let { it.name to z.readBytes() }
        }

    /** 只在設了它的那條執行緒上叫：讓那條執行緒停在拿時間的地方。 */
    val clockHook = ThreadLocal<() -> Unit>()
    /** 錄製器建檔（拿時間）的時候丟這個例外：像手機空間不足。 */
    @Volatile var recorderFault: Exception? = null
    /** 錄製中寫每一輪（取 GPS 欄）的時候丟這個例外：像錄到一半空間滿了。 */
    @Volatile var writeFault: Exception? = null
    /** 錄製器建檔（拿時間）的時候跑一次。 */
    @Volatile var onRecorderOpen: (() -> Unit)? = null
    override fun elapsedNanos(): Long { onRecorderOpen?.let { h -> if (Throwable().stackTrace.any { it.className == "rx.session.Recorder" }) { onRecorderOpen = null; h() } }; recorderFault?.let { e -> if (Throwable().stackTrace.any { it.className == "rx.session.Recorder" }) throw e }; clockHook.get()?.let { clockHook.remove(); it() }; return monotonicNanos() }

    /** 每次同步要傳的錄製。 */
    val synced = CopyOnWriteArrayList<List<String>>()
    override suspend fun syncNow(host: String, port: Int, me: SyncMe, computer: SyncComputer, rides: List<String>, pack: (String) -> Path?,
                                 defsRequest: Map<String, String>?, tunePackRequest: Map<String, String>?, progress: (Int, Int) -> Unit): SyncOutcome {
        synced += rides
        return SyncOutcome(rides, 0, emptyMap(), null, null)
    }

    override fun close() { root.deleteRecursively() }
}

/**
 * 一顆在記憶體裡的 ECU：握手、登入、頻道表、廣播由 [LogReplayTransport] 回；QB 的系統幀與 [tables] 的讀取由這裡回。
 */
class FakeEcu(password: Int = 888888) : Transport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sim = LogReplayTransport(scope, { _, _, _ -> 0L }, password = password)
    private val out = Channel<ByteArray>(Channel.UNLIMITED)
    private var last: Frame? = null
    private val sent = FrameParser { last = it }
    val received = CopyOnWriteArrayList<Frame>()

    /** 0x3000＋表號的單格表；null＝這張表讀不到。 */
    val tables = ConcurrentHashMap<Int, Int>()
    val unreadable: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    /** 讀 [tables] 之前先跑（可以停在這裡）。 */
    @Volatile var beforeTableRead: suspend () -> Unit = {}
    /** 寫 [tables] 之前先跑（可以停在這裡）；[refuseWrites] 裡的表 ECU 拒絕寫入。收下的寫入照順序記在 [tableWrites]。 */
    @Volatile var beforeTableWrite: suspend (Int) -> Unit = {}
    val refuseWrites: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    /** 這些表 ECU 回「收到」，值卻不變。 */
    val ignoreWrites: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    val tableWrites = CopyOnWriteArrayList<Pair<Int, Int>>()
    /** 回報車種代號（表 1001）05_18_10_01 與版本 V1 C17 A2：由這裡自己回，不靠底下那一層的預設值。 */
    fun withVehicle() = apply {
        identity[0x3000 + 1001 to 0] = byteArrayOf(0x01, 0x0A, 0x12, 0x05)
        for ((sub, v) in listOf(6 to 1, 8 to 17, 9 to 2)) identity[0x1018 to sub] = byteArrayOf(v.toByte(), 0, 0, 0)
    }
    private val identity = ConcurrentHashMap<Pair<Int, Int>, ByteArray>()
    /** QB 指令（第一個 byte）→ 回的狀態。 */
    @Volatile var qbStatus: (Int) -> Int = { 0 }
    /** 不廣播即時資料（ECU 在 bootloader 裡、或重開之後還沒有人重新啟動串流）。 */
    @Volatile var quiet = false
    var ioHeader = 4 to 10
    var calHeader = 4 to 10

    init {
        scope.launch {
            val p = FrameParser { f -> if (!(quiet && f.canId == CanId.broadcast(1))) out.trySend(f.encode()) }
            while (true) p.feed(sim.receive() ?: break)
        }
    }

    private fun reply(vararg b: Int) { out.trySend(Frame(CanId.LOGIN_REPLY, ByteArray(b.size) { b[it].toByte() }).encode()) }

    override suspend fun send(bytes: ByteArray) {
        last = null; sent.feed(bytes)
        val f = last ?: return sim.send(bytes)
        received += f
        if (f.canId == CanId.SYS && f.dlc > 0) when (val op = f.u8(0)) {
            0x40, 0x42, 0x70 -> { quiet = true; reply(op + 1, qbStatus(op)); return }
            0x3C -> { reply(0x3D, 0, 0, 0, ioHeader.first shr 8, ioHeader.first and 0xFF, ioHeader.second shr 8, ioHeader.second and 0xFF); return }
            0x38 -> { reply(0x39, 0, 0, 0, calHeader.first shr 8, calHeader.first and 0xFF, calHeader.second shr 8, calHeader.second and 0xFF); return }
        }
        if (f.canId == CanId.rpc(1) && f.dlc == 8 && f.u8(0) and 3 == 3 && (f.u8(1) or (f.u8(2) shl 8)) == Rpc.MON_ADDR) quiet = false
        if (f.canId == CanId.rpc(1) && f.dlc == 8 && f.u8(0) == 0x40) {
            val index = f.u8(1) or (f.u8(2) shl 8); val id = index - 0x3000
            identity[index to f.u8(3)]?.let { out.trySend(Frame(CanId.rpcReply(1), byteArrayOf(0x43, f.data[1], f.data[2], f.data[3]) + it).encode()); return }
            if (tables.containsKey(id) || id in unreadable) {
                beforeTableRead()
                val answer = tables[id]?.takeIf { id !in unreadable }?.let { byteArrayOf(0x4F, f.data[1], f.data[2], f.data[3], it.toByte(), 0, 0, 0) }
                out.trySend(if (answer != null) Frame(CanId.rpcReply(1), answer).encode() else Sdo.abortFrame(CanId.rpcReply(1), index, f.u8(3), 0x06020000L).encode())
                return
            }
        }
        if (f.canId == CanId.rpc(1) && f.dlc == 8 && f.u8(0) and 3 == 3) {
            val index = f.u8(1) or (f.u8(2) shl 8); val id = index - 0x3000
            if (tables.containsKey(id)) {
                beforeTableWrite(id)
                if (id in refuseWrites) out.trySend(Sdo.abortFrame(CanId.rpcReply(1), index, f.u8(3), 0x06010002L).encode())
                else {
                    if (id !in ignoreWrites) tables[id] = f.u8(4)
                    tableWrites += id to f.u8(4)
                    out.trySend(Frame(CanId.rpcReply(1), byteArrayOf(0x60, f.data[1], f.data[2], f.data[3], 0, 0, 0, 0)).encode())
                }
                return
            }
        }
        sim.send(bytes)
    }

    override suspend fun receive(): ByteArray? = out.receiveCatching().getOrNull()
    override fun close() { sim.close(); out.close(); scope.cancel() }
}

suspend fun <T> Flow<T>.within(ms: Long, what: String, match: (T) -> Boolean): T =
    try { withTimeout(ms) { first(match) } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("timed out after $ms ms: $what") }

/** 測試裡的等待一律有期限：到了就失敗，不會讓整個測試工作卡住。 */
suspend fun <T> atMost(ms: Long, what: String, block: suspend () -> T): T {
    var done = false
    var r: T? = null
    kotlinx.coroutines.withTimeoutOrNull(ms) { r = block(); done = true }
    if (!done) throw AssertionError("timed out after $ms ms: $what")
    @Suppress("UNCHECKED_CAST") return r as T
}

/** 收掉 [repo]（最多等 10 秒：不能中斷的工作卡住時，不把測試一起卡住）。 */
fun closeAll(repo: Repo, platform: FakePlatform) = kotlinx.coroutines.runBlocking {
    val job = repo.scope.coroutineContext[kotlinx.coroutines.Job]!!
    job.cancel()
    try { atMost(10_000, "the app scope to end") { job.join() } } finally { platform.close() }
}
