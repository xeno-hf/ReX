package io.github.xeno_hf.rex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import rx.session.Session
import rx.session.SessionState
import xb.link.QuickBurn
import xb.tune.Definitions
import xb.tune.ScaleData
import xb.tune.Tune
import xb.tune.TuneFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** App 層：錄製、同步、QB 與連線切換之間的交接。用記憶體裡的 ECU，時間是真的（每個測試幾秒）。 */
class RepoTest {
    private val platform = FakePlatform().apply {
        prefs["syncComputer"] = "pc-1|Test PC"; passwords[Repo.SYNC_TOKEN_SLOT] = "0".repeat(64)
        prefs["autoRecord"] = true
    }
    private val repo = Repo(platform).apply { loadRegistry() }

    @AfterTest fun cleanUp() = closeAll(repo, platform)

    private suspend fun connect(ecu: FakeEcu): Session {
        platform.links += ecu
        val old = repo.session
        repo.connect(Target.Ecu("test"))
        withinSession(old)
        repo.state.within(15_000, "streaming") { it == SessionState.Streaming }
        return repo.session!!
    }

    private suspend fun withinSession(old: Session?) { repeat(500) { if (repo.session != null && repo.session !== old) return; delay(10) }; error("no session") }
    private suspend fun recordingOn() = repo.recording.within(8_000, "recording to start") { it != null }!!

    private fun stock(vararg values: Pair<Int, Int>): Tune {
        val tabs = values.joinToString("") { (id, _) -> """<Tab name="T$id" absid="$id"><Tinf>$id,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>""" }
        val rows = values.joinToString("") { (id, v) -> """<Table name="T$id" absid="$id">$v</Table>""" }
        return Tune(Definitions.parse("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>"), ScaleData("test", emptyMap()),
            TuneFile.parse("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>"))
    }

    private val key = byteArrayOf(0x40, 0x11, 0x22, 0x33, 0x44)
    private val plan = listOf(
        QuickBurn.Group(QuickBurn.Stage.FIRMWARE, QuickBurn.Kind.KEY, listOf(key), byteArrayOf(0x41, 0)),
        QuickBurn.Group(QuickBurn.Stage.FIRMWARE, QuickBurn.Kind.RESET, listOf(byteArrayOf(0x70)), byteArrayOf(0x71, 0)),
    )
    private val io = byteArrayOf(1, 2, 3, 4)
    /** 跟 ECU 回報的校正（[FakeEcu.calHeader]）總和不同：燒完要逐表核對。 */
    private val calOther = byteArrayOf(1, 2, 3, 5)
    private suspend fun burn(s: Session, stock: Tune, generation: Long = s.generation) =
        // QB 本身不能取消：在別的 scope 跑、這裡等到期限，卡住了也只是這個測試失敗
        atMost(60_000, "QB to finish") { CoroutineScope(Dispatchers.Default).async { repo.quickBurn(s, generation, plan, 7, io, calOther, stock) { _, _ -> } }.await() }

    /** 停錄之後、收檔做完之前按同步：這一筆不傳（XB 之後會把同名的當成已經有了）；收完再同步就會傳。 */
    @Test fun aRecordingStillBeingClosedIsNotSynced() = runBlocking {
        connect(FakeEcu())
        val name = recordingOn().dir.name
        val closing = CountDownLatch(1); val go = CountDownLatch(1)
        val stopper = thread { platform.clockHook.set { closing.countDown(); go.await(10, TimeUnit.SECONDS) }; repo.stopRecording() }
        try {
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            assertNull(repo.recording.value, "停錄已經把 recording 清掉了")
            repo.syncNow()
            repo.syncStatus.within(5_000, "sync") { it is Repo.SyncStatus.Done }
            assertFalse(name in platform.synced.last(), "收檔中的錄製被列入同步：${platform.synced.last()}")
        } finally { go.countDown(); stopper.join(10_000) }
        assertFalse(stopper.isAlive, "收檔沒有做完")
        repo.syncNow()
        repeat(200) { if (platform.synced.size == 2) return@repeat; delay(10) }
        assertTrue(name in platform.synced.last(), "收完的錄製要同步：${platform.synced.last()}")
    }

    private suspend fun awaitTableRead(ecu: FakeEcu) {
        repeat(1500) { if (ecu.received.any { it.canId == 0x601 && it.dlc == 8 && it.u8(0) == 0x40 && it.u8(1) == 1 && it.u8(2) == 0x30 }) return; delay(10) }
        throw AssertionError("QB did not reach the table comparison")
    }

    /** QB 逐表核對期間 ECU 已經恢復串流，之後狀態不再變：QB 結束後要自己補開錄製。 */
    @Test fun autoRecordingResumesAfterQbWhenStreamingCameBackFirst() = runBlocking {
        val ecu = FakeEcu().apply { tables[1] = 10 }
        val s = connect(ecu)
        val before = recordingOn().dir.name
        val hold = CompletableDeferred<Unit>()
        ecu.beforeTableRead = { hold.await() }
        val qb = CoroutineScope(Dispatchers.Default).async { burn(s, stock(1 to 10)) }
        try {
            repo.qbBurning.within(5_000, "QB to start") { it }
            // 讀表停著：ECU 重新登入、恢復串流，QB 還沒結束
            awaitTableRead(ecu)
            s.state.within(15_000, "streaming during QB") { it == SessionState.Streaming }
            delay(300)
            assertTrue(repo.qbBurning.value); assertNull(repo.recording.value, "QB 期間不錄")
        } finally { hold.complete(Unit) }
        assertNull(atMost(30_000, "QB to finish") { qb.await() }.error)
        val after = recordingOn().dir.name
        assertTrue(after != before)
    }

    /** 上一條連線的開錄還卡在讀型號時，新連線第一次串流就要開錄，不能等下一次狀態變化。 */
    @Test fun theFirstAutoRecordingOfANewSessionIsNotBlockedByTheOldOne() = runBlocking {
        // 登入被拒：開錄前會等登入等好幾秒
        connect(FakeEcu(password = 123456))
        delay(200)
        assertNull(repo.recording.value)
        val s = connect(FakeEcu())
        repo.recording.within(2_000, "the new session to start recording") { it != null }
        assertTrue(repo.session === s)
        // 舊的那一個結束之後不會再掛上、也不留空資料夾
        delay(6_000)
        assertEquals(1, Fs.list(repo.sessionsRoot).size, "${Fs.list(repo.sessionsRoot)}")
    }

    /** QB 第一組就失敗：診斷頁的近期幀、事件與失敗原因都不能有 bootloader 金鑰。 */
    @Test fun aFailedQbLeavesNoKeyInTheDiagnostics() = runBlocking {
        val ecu = FakeEcu().apply { qbStatus = { 1 } }
        val s = connect(ecu)
        val r = burn(s, stock(1 to 10))
        assertNotNull(r.error)
        assertTrue(ecu.received.any { it.data.contentEquals(key) }, "金鑰幀有送到 ECU")
        assertTrue(repo.recentFrames().none { (_, _, f) -> f.data.contentEquals(key) }, "診斷頁看得到金鑰幀")
        for (text in repo.events.value + r.error!!) assertFalse("11 22 33 44" in text || "11223344" in text, text)
    }

    /** 換目標換到一半失敗（體驗模式沒有紀錄可以播）：舊連線拆掉了，前景服務也要停。 */
    @Test fun aFailedTargetChangeStopsTheForegroundService() = runBlocking {
        connect(FakeEcu())
        assertEquals(listOf(true), platform.active.toList())
        repo.connect(Target.Demo(null))
        repeat(300) { if (platform.active.lastOrNull() == false) return@repeat; delay(10) }
        assertEquals(false, platform.active.last(), "背景保活還開著：${platform.active}")
        assertNull(repo.session); assertNull(repo.target.value)
    }

    /** 斷線要求跟 QB 收尾撞在一起：只要回了「燒錄中，先不斷」，QB 結束後就一定要斷。 */
    @Test fun aDisconnectRequestedWhileQbIsEndingIsNeverLost() = runBlocking {
        platform.prefs["autoRecord"] = false; repo.setAutoRecord(false)
        val spin = java.util.Random(1)
        repeat(1500) { round ->
            val old = repo.session
            repo.connect(Target.Ecu("test"))
            withinSession(old)
            val s = repo.session!!
            val near = CountDownLatch(1)
            var accepted = true
            val stopper = thread { if (near.await(20, TimeUnit.SECONDS)) accepted = repo.disconnect() }
            // 保活沒生效：什麼都不送就結束，馬上收尾；結束的時機跟另一條執行緒的斷線要求對在一起
            platform.keepAlive = { near.countDown(); val until = System.nanoTime() + spin.nextInt(60_000); while (System.nanoTime() < until) Thread.onSpinWait(); false }
            try { burn(s, stock(1 to 10)) } finally { near.countDown(); stopper.join(10_000) }
            assertFalse(stopper.isAlive, "round $round: disconnect() did not return")
            repeat(200) { if (repo.session !== s) return@repeat; delay(5) }
            assertTrue(repo.session !== s, "round $round: accepted=$accepted, the disconnect request was lost")
        }
    }

    /** 打標記的同時停錄：標記寫在自己的檔案裡，不能再出現在畫面的即時標記。 */
    @Test fun aMarkFinishedAfterTheRecordingStoppedIsNotShown() = runBlocking {
        connect(FakeEcu())
        recordingOn()
        var stopper: Thread? = null
        val m = repo.mark { n ->
            if (stopper == null) {
                stopper = thread { repo.stopRecording() }
                val until = System.nanoTime() + 5_000_000_000
                while (repo.recording.value != null && System.nanoTime() < until) Thread.sleep(1)
            }
            "#$n"
        }
        stopper!!.join(10_000); assertFalse(stopper!!.isAlive, "停錄沒有做完")
        assertNotNull(m)
        assertNull(repo.recording.value)
        assertTrue(repo.liveMarks.value.isEmpty(), "停錄之後不該有即時標記")
    }

    /** 逐表核對：讀不到的表另外列，不混在「跟原廠不同」裡。 */
    @Test fun unreadableTablesAreReportedSeparatelyAfterQb() = runBlocking {
        val ecu = FakeEcu().apply { tables[1] = 11; tables[2] = 20; unreadable += 3 }
        val r = burn(connect(ecu), stock(1 to 10, 2 to 20, 3 to 30))
        assertNull(r.error)
        assertEquals(listOf("1 T1"), r.differs)
        assertEquals(listOf("3 T3"), r.unreadable)
        assertNull(r.notCompared)
    }

    /** 逐表核對讀到一半斷線：沒核對成要照實講，不混進「跟原廠不同」的表裡。 */
    @Test fun anInterruptedReadBackIsReportedAsNotCompared() = runBlocking {
        val first = FakeEcu().apply { tables[1] = 10; tables[2] = 20 }
        val second = FakeEcu().apply { tables[1] = 99; tables[2] = 99 }
        val s = connect(first)
        platform.links += second
        var dropped = false
        first.beforeTableRead = { dropped = true; first.close() }
        val r = burn(s, stock(1 to 10, 2 to 20))
        assertTrue(dropped)
        assertNull(r.error)
        assertNotNull(r.notCompared, "differs=${r.differs}")
        assertTrue(r.differs.isEmpty() && r.unreadable.isEmpty(), "differs=${r.differs} unreadable=${r.unreadable}")
    }

    /** 燒錄期間把自動錄製關掉：QB 結束後不能又自己開始錄（開著 GPS 的話還會錄進位置）。 */
    @Test fun autoRecordingTurnedOffDuringQbStaysOff() = runBlocking {
        val ecu = FakeEcu().apply { tables[1] = 10 }
        val s = connect(ecu)
        recordingOn()
        val hold = CompletableDeferred<Unit>()
        ecu.beforeTableRead = { hold.await() }
        val qb = CoroutineScope(Dispatchers.Default).async { burn(s, stock(1 to 10)) }
        try {
            repo.qbBurning.within(5_000, "QB to start") { it }
            awaitTableRead(ecu)
            repo.setAutoRecord(false)
        } finally { hold.complete(Unit) }
        assertNull(atMost(30_000, "QB to finish") { qb.await() }.error)
        s.state.within(15_000, "streaming after QB") { it == SessionState.Streaming }
        delay(2_000)
        assertNull(repo.recording.value, "使用者關掉了自動錄製")
        assertEquals(1, Fs.list(repo.sessionsRoot).size)
    }

    /** 為了換頻道表停掉的手動錄製要接續：這是使用者正在錄的那一筆，跟自動錄製的設定無關。 */
    @Test fun aRecordingStoppedForAChannelChangeContinuesWithoutAutoRecord() = runBlocking {
        repo.setAutoRecord(false)
        repo.upsertPreset(rx.session.Presets.Preset("few", "few", "", listOf(26))); repo.presetId = "few"
        val s = connect(FakeEcu())
        assertNull(repo.recording.value)
        repo.startRecording()
        val first = recordingOn().dir.name
        val extra = repo.registry.value!!.values.keys.first { id -> id > 0 && s.requestedTable.entries.none { it.absid == id } }
        repo.calWatch(listOf(extra))
        repo.recording.within(10_000, "the recording to continue") { it != null && it.dir.name != first }
        Unit
    }

    /** 加通道的時候剛好在開錄：掛上的那一份用的是舊欄位，換表之後要用新欄位另外錄一份。 */
    @Test fun aRecordingStartedJustBeforeAChannelChangeIsSplit() = runBlocking {
        repo.setAutoRecord(false)
        repo.upsertPreset(rx.session.Presets.Preset("few", "few", "", listOf(26))); repo.presetId = "few"
        val s = connect(FakeEcu())
        val extra = repo.registry.value!!.values.keys.first { id -> id > 0 && s.requestedTable.entries.none { it.absid == id } }
        val before = java.util.concurrent.atomic.AtomicReference<Set<String>>(emptySet())
        platform.onRecorderOpen = { before.set(repo.openRecordings.value); repo.calWatch(listOf(extra)) }
        repo.startRecording()
        repo.recording.within(15_000, "a recording with the new channels") { it != null && before.get().isNotEmpty() && it.dir.name !in before.get() }
        assertTrue(s.table.entries.any { it.absid == extra })
    }

    /** 剛掛上的錄製因為加通道停掉、串流也恢復了，原本那次開錄才收尾：還是要接著錄。 */
    @Test fun aSplitRecordingContinuesEvenIfTheFirstStartFinishesLate() = runBlocking {
        repo.setAutoRecord(false)
        repo.upsertPreset(rx.session.Presets.Preset("few", "few", "", listOf(26))); repo.presetId = "few"
        val s = connect(FakeEcu())
        val extra = repo.registry.value!!.values.keys.first { id -> id > 0 && s.requestedTable.entries.none { it.absid == id } }
        val held = java.util.concurrent.atomic.AtomicBoolean(false); val split = java.util.concurrent.atomic.AtomicBoolean(false)
        // 寫下「Recording ->」的那一刻錄製已經掛上、開錄還沒收尾：在這裡停住那個協程
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch {
            repo.events.collect { l ->
                if (l.lastOrNull()?.contains("Recording ->") == true && held.compareAndSet(false, true)) {
                    repo.calWatch(listOf(extra))
                    val end = System.nanoTime() + 10_000_000_000
                    while (!(s.table.entries.any { it.absid == extra } && s.state.value == SessionState.Streaming && s.loggedIn.value) && System.nanoTime() < end) Thread.sleep(10)
                    Thread.sleep(300)
                    split.set(repo.recording.value == null)
                }
            }
        }
        try {
            repo.startRecording()
            repeat(1500) { if (split.get()) return@repeat; delay(10) }
            assertTrue(split.get(), "沒有走到要測的情形")
            repo.recording.within(10_000, "the recording to continue") { it != null }
        } finally { watcher.cancel() }
        Unit
    }

    /** 開錄失敗的共同檢查：有原因、沒留東西、連線照舊，沒有例外跑出 App 的協程（手機上那會讓 App 結束）。 */
    private suspend fun recordingFails(uncaught: List<Throwable>, s: Session) {
        val e = repo.recordingError.within(8_000, "the recording error") { it != null }!!
        assertTrue(e.reason.isNotBlank())
        repeat(200) { if (repo.openRecordings.value.isEmpty()) return@repeat; delay(10) }
        assertTrue(repo.openRecordings.value.isEmpty(), "登記沒有撤銷：${repo.openRecordings.value}")
        assertNull(repo.recording.value)
        assertTrue(repo.events.value.any { "Recording did not start" in it }, "${repo.events.value.takeLast(5)}")
        delay(300)
        assertTrue(repo.session === s && s.state.value == SessionState.Streaming && s.loggedIn.value, "連線要留著：${s.state.value}")
        assertTrue(uncaught.isEmpty(), "例外跑出去了：$uncaught")
    }

    private suspend fun <T> catchingUncaught(block: suspend (List<Throwable>) -> T): T {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> seen += e }
        try { return block(seen) } finally { Thread.setDefaultUncaughtExceptionHandler(before) }
    }

    /** 錄製資料夾建不起來：這次沒錄成，講原因，連線照舊；好了之後可以再錄。 */
    @Test fun aRecordingThatCannotCreateItsFolderIsReported() = runBlocking {
        catchingUncaught { uncaught ->
            val normal = platform.sessionsAt
            val blocked = java.io.File(platform.root, "a-file").apply { writeText("x") }
            platform.sessionsAt = { kotlinx.io.files.Path(java.io.File(blocked, "sessions").path) }
            val s = connect(FakeEcu())
            recordingFails(uncaught, s)
            platform.sessionsAt = normal
            repo.startRecording()
            recordingOn()
            assertNull(repo.recordingError.value, "錄成了就不再顯示上次的失敗")
        }
    }

    /** 資料夾建好了、檔案開不起來（空間不足）：做到一半的資料夾要刪掉，登記要撤銷。 */
    @Test fun aRecordingThatCannotCreateItsFilesLeavesNothingBehind() = runBlocking {
        catchingUncaught { uncaught ->
            platform.recorderFault = java.io.IOException("No space left on device")
            val s = connect(FakeEcu())
            recordingFails(uncaught, s)
            assertTrue("No space left" in repo.recordingError.value!!.reason)
            assertTrue(Fs.list(repo.sessionsRoot).isEmpty(), "留下了半成品：${Fs.list(repo.sessionsRoot)}")
            platform.recorderFault = null
            repo.startRecording()
            recordingOn()
            Unit
        }
    }

    /** 開錄讀完型號、正在建檔的時候斷線，重連後是另一顆 ECU：不能拿舊的型號與欄位去錄新的那一顆，要重來。 */
    @Test fun aRecordingIsNotStartedWithTheDetailsOfThePreviousConnection() = runBlocking {
        val first = FakeEcu(); val second = FakeEcu().withVehicle()
        platform.links += first; platform.links += second
        // 丟掉的那一筆用過的名稱不能再用：同步可能已經列到它了，之後才打包
        val names = java.util.Collections.synchronizedList(ArrayList<String>())
        platform.onRecorderOpen = {
            names += repo.openRecordings.value
            val s = repo.session!!; val before = s.generation
            first.close()
            val end = System.nanoTime() + 15_000_000_000
            while ((s.generation == before || s.state.value != SessionState.Streaming) && System.nanoTime() < end) Thread.sleep(20)
        }
        repo.connect(Target.Ecu("test"))
        val rec = repo.recording.within(40_000, "recording to start") { it != null }!!
        repo.stopRecording()
        assertTrue("05_18_10_01" in Fs.readText(kotlinx.io.files.Path(rec.dir, "meta.json")), Fs.readText(kotlinx.io.files.Path(rec.dir, "meta.json")))
        assertEquals(listOf(rec.dir.name), SessionDir.names(repo.sessionsRoot), "做到一半的那一筆要刪掉")
        assertTrue(names.isNotEmpty() && rec.dir.name !in names.first(), "$names")
    }

    /** 錄到一半寫不進去：只停這一筆、講原因、收檔後可以同步；連線不斷，也不會一直重開。 */
    @Test fun aRecordingThatFailsMidwayStopsWithoutDroppingTheConnection() = runBlocking {
        catchingUncaught { uncaught ->
            val s = connect(FakeEcu())
            val rec = recordingOn()
            val generation = s.generation
            platform.writeFault = java.io.IOException("No space left on device")
            val e = repo.recordingError.within(8_000, "the recording error") { it != null }!!
            assertTrue(e.started && "No space left" in e.reason)
            assertNull(repo.recording.value)
            repo.openRecordings.within(8_000, "the recording to be released") { it.isEmpty() }
            delay(500)
            assertNull(repo.recording.value, "不自動重開")
            assertTrue(repo.session === s && s.generation == generation && s.state.value == SessionState.Streaming && s.loggedIn.value, "連線要留著：${s.state.value}")
            assertTrue(rec.dir.name in SessionDir.names(repo.sessionsRoot), "錄到的留著")
            assertTrue(uncaught.isEmpty(), "例外跑出去了：$uncaught")
            platform.writeFault = null
            repo.startRecording()
            recordingOn()
            assertNull(repo.recordingError.value)
        }
    }

    /** 有一筆錄製的內容讀不到（正在被刪掉）：同步照樣做，清單照樣列出其他的。 */
    @Test fun aRecordingThatCannotBeReadDoesNotBreakSyncOrTheList() = runBlocking {
        val root = repo.sessionsRoot
        Fs.writeText(kotlinx.io.files.Path(root, "ECU_20260101_000001", "meta.json"), "{\"rounds\": 5, \"frames\": 6}")
        // meta.json 在、但讀不出來：跟「檢查存在之後、讀之前被刪掉」走同一條路
        Fs.mkdirs(kotlinx.io.files.Path(root, "ECU_20260101_000002", "meta.json"))
        val list = SessionDir.list(root)
        assertEquals(5L, list.single { it.dir.name == "ECU_20260101_000001" }.rounds)
        repo.syncNow()
        repo.syncStatus.within(5_000, "sync") { it is Repo.SyncStatus.Done }
        assertTrue("ECU_20260101_000001" in platform.synced.last())
    }

    /** 錄製資料夾整個讀不到：同步要以失敗結束，不能停在「同步中」。 */
    @Test fun aSyncThatCannotListTheRecordingsFails() = runBlocking {
        platform.sessionsAt = { throw java.io.IOException("storage not available") }
        try {
            repo.syncNow()
            val st = repo.syncStatus.within(5_000, "sync to end") { it is Repo.SyncStatus.Failed } as Repo.SyncStatus.Failed
            assertTrue("storage not available" in st.reason, st.reason)
        } finally { platform.sessionsAt = { kotlinx.io.files.Path(java.io.File(platform.root, "sessions").path) } }
    }
}
