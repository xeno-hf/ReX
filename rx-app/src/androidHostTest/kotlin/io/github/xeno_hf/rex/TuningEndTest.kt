package io.github.xeno_hf.rex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import xb.tune.Cell
import xb.tune.Definitions
import xb.tune.TunePack
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 結束調校：按下的那一刻起不能再改，還沒送的送完；沒確認寫進 ECU 的表要講出來，不能安靜地結束。用記憶體裡的 ECU 與兩張表的調校包。 */
class TuningEndTest {
    private val platform = FakePlatform().apply { prefs["autoRecord"] = false }
    private val repo = Repo(platform).apply { loadRegistry() }
    private val t get() = repo.tuning

    @AfterTest fun cleanUp() = closeAll(repo, platform)

    private fun pack(): ByteArray {
        val tabs = listOf(501, 502).joinToString("") { """<Tab name="T$it" absid="$it"><Tinf>$it,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>""" }
        val control = "<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>"
        val rows = listOf(501, 502).joinToString("") { """<Table name="T$it" absid="$it">1</Table>""" }
        val files = mapOf(
            TunePack.MANIFEST to TunePack.writeManifest(mapOf("format" to TunePack.FORMAT, "platform" to "S3", "map_type" to "AMX", "c" to "17",
                "table_id" to "05_18_10_01", "serial" to (Definitions.parse(control).serial ?: ""))),
            TunePack.CONTROL to control,
            TunePack.SCALES to "<ScaleData></ScaleData>",
            TunePack.TEMPLATE to "<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>17</C_Code><A_Code>2</A_Code><Table_ID>05_18_10_01</Table_ID>" +
                "<LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>",
        )
        return ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> for ((n, s) in files) { z.putNextEntry(ZipEntry(n)); z.write(s.encodeToByteArray()) } } }.toByteArray()
    }

    private suspend fun ready(ecu: FakeEcu): Tuning.Work {
        ecu.withVehicle(); ecu.tables[501] = 10; ecu.tables[502] = 20
        assertNull(t.savePack(pack()))
        platform.links += ecu
        repo.connect(Target.Ecu("test"))
        repo.ecuLoggedIn.within(15_000, "login") { it }
        repo.state.within(15_000, "streaming") { it == rx.session.SessionState.Streaming }
        t.start()
        val st = t.state.within(20_000, "tuning to be ready") { it is Tuning.State.Ready || it is Tuning.State.Failed || it is Tuning.State.NoPack }
        assertTrue(st is Tuning.State.Ready, (st as? Tuning.State.Failed)?.reason ?: "$st")
        return st.work
    }

    /** 改一格並交給調校層：不先問 [Tuning.writable]，像忘了檢查的入口。 */
    private fun change(w: Tuning.Work, id: Int, v: Long) { w.tune.setRaw(id, Cell(0, 0), v); t.edited(id) }
    private suspend fun ended() = t.state.within(20_000, "tuning to end") { it !is Tuning.State.Ready && it !is Tuning.State.Ending }

    /** 沒有沒確認的：送完就回到閒置，沒有多餘的提醒。 */
    @Test fun stoppingSendsWhatIsLeftAndGoesIdle() = runBlocking {
        val ecu = FakeEcu(); val w = ready(ecu)
        change(w, 501, 11)
        t.stop()
        assertEquals<Any>(Tuning.State.Idle, ended())
        assertEquals(listOf(501 to 11), ecu.tableWrites.toList())
        assertFalse(repo.session!!.calibrationEnabled)
    }

    /** ECU 回得慢、還在送最後一批的時候又改：不收、不送，也不會看起來像改成功了。 */
    @Test fun editsWhileTheLastWritesAreBeingSentAreRefusedAndReported() = runBlocking {
        val ecu = FakeEcu(); val w = ready(ecu)
        val writing = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        ecu.beforeTableWrite = { writing.complete(Unit); hold.await() }
        change(w, 501, 11)
        assertTrue(t.writable(w, 502))
        t.stop()
        // 從 stop 回來的那一刻起，每個入口都不能改
        try {
            assertNull(t.work); assertFalse(t.writable(w, 502)); assertTrue(t.undoLocked(w))
            atMost(5_000, "the last write") { writing.await() }
            assertFalse(t.writable(w, 501) || t.writable(w, 502))
            assertNull(t.writeTable(502)); assertNull(t.restore())
            t.start()
            assertTrue(t.state.value is Tuning.State.Ending)
            change(w, 502, 22)
        } finally { hold.complete(Unit) }
        val end = ended() as Tuning.State.Unconfirmed
        assertEquals(listOf("T502 #502"), end.tables); assertNull(end.reason)
        assertEquals(listOf(501 to 11), ecu.tableWrites.toList(), "收尾之前改的送完，之後改的不送")
        delay(1_500)
        assertEquals(1, ecu.tableWrites.size)
    }

    /** ECU 回了收到、讀回卻沒變（編輯器會被換回 ECU 的值，狀態看起來已同步）：照樣講出是哪張表。 */
    @Test fun aLastWriteTheEcuDidNotTakeIsReported() = runBlocking {
        val ecu = FakeEcu(); val w = ready(ecu)
        ecu.ignoreWrites += 501
        change(w, 501, 11); change(w, 502, 21)
        t.stop()
        val end = ended() as Tuning.State.Unconfirmed
        assertEquals(listOf("T501 #501"), end.tables)
        assertEquals(10, ecu.tables[501]); assertEquals(21, ecu.tables[502])
    }

    /** 收尾中按的儀表鈕等收完才寫，不跟最後一批寫入交錯。 */
    @Test fun aDashWriteDuringTheEndingWaitsForIt() = runBlocking {
        val ecu = FakeEcu(); val w = ready(ecu)
        val writing = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        ecu.beforeTableWrite = { writing.complete(Unit); hold.await() }
        change(w, 501, 11)
        t.stop()
        var wrote = false
        val press = t.pressed(repo.session!!)
        val dash = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async { t.dashWrite(press, rx.protocol.DashFn.TC) { _, _, _ -> wrote = true } }
        try { atMost(5_000, "the last write") { writing.await() }; delay(200); assertFalse(wrote) } finally { hold.complete(Unit) }
        assertEquals<Any>(Tuning.State.Idle, ended())
        atMost(5_000, "the dash write") { dash.await() }
        assertTrue(wrote)
    }

    /** 最後一次寫入被 ECU 拒絕：講出是哪張表。 */
    @Test fun aRefusedLastWriteIsReported() = runBlocking {
        val ecu = FakeEcu(); val w = ready(ecu)
        ecu.refuseWrites += 501
        change(w, 501, 11); change(w, 502, 22)
        t.stop()
        assertEquals(listOf("T501 #501"), (ended() as Tuning.State.Unconfirmed).tables)
        assertEquals(listOf(502 to 22), ecu.tableWrites.toList())
        // 提醒不擋重新開始
        ecu.refuseWrites.clear()
        t.start()
        t.state.within(20_000, "tuning to be ready again") { it is Tuning.State.Ready }
        Unit
    }

    /** 連線斷了、還有沒送的修改：原因跟哪張表都要講。 */
    @Test fun aLostConnectionReportsTheUnsentTables() = runBlocking {
        val ecu = FakeEcu(); val w = ready(ecu)
        change(w, 502, 22)
        ecu.close()
        val end = ended() as Tuning.State.Unconfirmed
        assertEquals(listOf("T502 #502"), end.tables); assertFalse(end.reason.isNullOrBlank())
        assertTrue(ecu.tableWrites.isEmpty())
    }

    /** QB 前的收尾：整份調校換成原廠了，之前沒確認的修改就不用提；一幀都沒送的話 ECU 還是原本的調校，照樣要講。 */
    @Test fun unconfirmedTablesBeforeQbAreReportedOnlyWhenNothingWasReplaced() = runBlocking {
        val ecu = FakeEcu(); var w = ready(ecu)
        ecu.refuseWrites += 501
        change(w, 501, 11)
        t.whileStopped(replaced = { it }) { assertEquals<Any>(Tuning.State.Idle, t.state.value); false }
        assertEquals(listOf("T501 #501"), (t.state.value as Tuning.State.Unconfirmed).tables)
        // 沒有調校可以收的這一次也一樣：上次留下的提醒，沒換掉就留著，換掉了才拿掉
        t.whileStopped(replaced = { it }) { false }
        assertTrue(t.state.value is Tuning.State.Unconfirmed)
        t.whileStopped(replaced = { it }) { true }
        assertEquals<Any>(Tuning.State.Idle, t.state.value)
        t.start()
        w = (t.state.within(20_000, "tuning to be ready again") { it is Tuning.State.Ready } as Tuning.State.Ready).work
        change(w, 501, 12)
        t.whileStopped(replaced = { it }) { true }
        assertEquals<Any>(Tuning.State.Idle, t.state.value)
    }
}
