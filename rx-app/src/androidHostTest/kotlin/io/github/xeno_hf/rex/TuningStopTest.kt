package io.github.xeno_hf.rex

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 調校的開始與收尾互斥。連線停在還沒登入：[Tuning.start] 會一直等登入。 */
class TuningStopTest {
    private val platform = FakePlatform()
    private val repo = Repo(platform).apply { loadRegistry() }

    @AfterTest fun cleanUp() = closeAll(repo, platform)

    private suspend fun connect() {
        platform.links += FakeEcu(password = 123456)
        repo.connect(Target.Ecu("test"))
        repo.state.within(15_000, "streaming") { it == rx.session.SessionState.Streaming }
    }

    /** 收尾還沒做完時又按開始：不會有「新的調校在跑、畫面卻被舊的收尾改回閒置」。 */
    @Test fun aStartDuringAStopIsNotOverwrittenByThatStop() = runBlocking {
        connect()
        val t = repo.tuning
        // 收尾完的那一刻按開始可能還被擋著：再按就會開。畫面一直停在閒置（舊的收尾蓋掉新開始的）就是錯
        suspend fun startUntilOpening(what: String) {
            val until = System.nanoTime() + 2_000_000_000
            while (t.state.value != Tuning.State.Opening) { assertTrue(System.nanoTime() < until, "$what: ${t.state.value}"); t.start(); delay(1) }
        }
        repeat(300) { round ->
            startUntilOpening("round $round")
            val until = System.nanoTime() + 2_000_000
            t.stop(); t.stop()
            while (System.nanoTime() < until) t.start()
            delay(5)
            startUntilOpening("round $round, after the stops")
            t.stop()
            t.state.within(2_000, "idle (round $round)") { it == Tuning.State.Idle }
        }
    }

    /** QB 從收掉調校到燒完的整段，都不能開始調校。 */
    @Test fun tuningCannotStartWhileQbHoldsIt() = runBlocking {
        connect()
        val t = repo.tuning
        t.whileStopped {
            t.start(); delay(50)
            assertEquals(Tuning.State.Idle, t.state.value)
        }
        t.start()
        t.state.within(2_000, "opening") { it == Tuning.State.Opening }
        t.stop()
    }

    /** 每次匯入 XTune 安裝檔用不同的暫存檔；一份做完（或失敗）不會刪到另一份。 */
    @Test fun twoXTuneImportsDoNotShareAFile() = runBlocking {
        val a = repo.xtune.newImportFile(); val b = repo.xtune.newImportFile()
        assertNotEquals(a, b)
        Fs.writeBytes(a, ByteArray(16)); Fs.writeBytes(b, ByteArray(16))
        assertTrue(repo.xtune.import(a) != null, "不是安裝檔")
        assertTrue(!Fs.exists(a) && Fs.exists(b), "第二份的檔案還在")
        val c = repo.xtune.newImportFile(); Fs.writeBytes(c, ByteArray(16))
        atMost(20_000, "both imports") { listOf(repo.scope.async { repo.xtune.import(b) }, repo.scope.async { repo.xtune.import(c) }).awaitAll() }
        assertTrue(!Fs.exists(b) && !Fs.exists(c) && !repo.xtune.importing.value)
    }

    private fun notAnInstaller(): suspend (kotlinx.io.files.Path) -> Unit = { Fs.writeBytes(it, ByteArray(16)) }

    /**
     * 從選好檔、開始複製就是「匯入中」：複製的期間不收第二份（它的檔案一個位元組都不寫），畫面離開不影響，結果留在 App 層。
     * 這段期間不能開始調校、不能準備 QB，而且講得出原因。
     */
    @Test fun anImportCountsFromTheCopyAndKeepsOthersOut() = runBlocking {
        connect()
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        var first: kotlinx.io.files.Path? = null
        try {
            assertEquals(null, repo.xtune.startImport { first = it; Fs.writeBytes(it, ByteArray(16)); hold.await() })
            assertTrue(repo.xtune.importing.value, "複製中就是匯入中")
            var copied = false
            assertTrue(!repo.xtune.startImport { copied = true }.isNullOrBlank(), "第二份要講原因")
            repo.tuning.start()
            val why = (repo.tuning.state.value as Tuning.State.Failed).reason
            repo.qb.prepare()
            assertEquals(why, (repo.qb.state.value as QuickBurnFlow.State.Failed).reason)
            delay(100)
            assertTrue(!copied && repo.xtune.importing.value && repo.xtune.result.value == null)
        } finally { hold.complete(Unit) }
        repo.xtune.importing.within(10_000, "the import to finish") { !it }
        assertTrue(repo.xtune.result.value!!.error != null, "不是安裝檔")
        assertTrue(!Fs.exists(first!!), "複本要刪掉")
        // 做完就可以開始調校了
        repo.tuning.start()
        repo.tuning.state.within(2_000, "opening") { it == Tuning.State.Opening }
        // 反過來：準備調校的期間不能匯入，選好的檔不複製
        var copied = false
        assertTrue(!repo.xtune.startImport { copied = true }.isNullOrBlank())
        val file = repo.xtune.newImportFile(); Fs.writeBytes(file, ByteArray(16))
        assertTrue(!repo.xtune.import(file).isNullOrBlank() && !Fs.exists(file))
        assertTrue(!copied && !repo.xtune.importing.value)
        repo.tuning.stop()
        repo.tuning.state.within(5_000, "idle") { it == Tuning.State.Idle }
        // 準備的工作退出之後就可以匯入
        assertEquals(null, repo.xtune.startImport(notAnInstaller()))
        repo.xtune.importing.within(10_000, "the import to finish") { !it }
        Unit
    }

    /** 複製失敗：結果講原因，不留檔案，之後可以再選。 */
    @Test fun aFailedCopyIsReportedAsTheImportResult() = runBlocking {
        assertEquals(null, repo.xtune.startImport { Fs.writeBytes(it, ByteArray(4)); error("Cannot read file") })
        repo.xtune.result.within(5_000, "the result") { it != null }
        repo.xtune.importing.within(5_000, "the import to finish") { !it }
        assertEquals("Cannot read file", repo.xtune.result.value!!.error)
        assertTrue(Fs.list(repo.xtune.newImportFile().parent!!).isEmpty())
    }

    /** 準備 QB 的期間（正在讀金鑰與定義檔）不能匯入。 */
    @Test fun anImportCannotStartWhileQbIsBeingPrepared() = runBlocking {
        platform.links += FakeEcu()
        repo.connect(Target.Ecu("test"))
        repo.ecuLoggedIn.within(15_000, "login") { it }
        val reading = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        platform.onSecretRead = { if (it == XTuneDefs.SLOT) { reading.countDown(); go.await(10, java.util.concurrent.TimeUnit.SECONDS) } }
        try {
            repo.qb.prepare()
            assertTrue(reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals<Any>(QuickBurnFlow.State.Preparing, repo.qb.state.value)
            assertTrue(!repo.xtune.startImport(notAnInstaller()).isNullOrBlank())
            assertTrue(!repo.xtune.importing.value)
        } finally { platform.onSecretRead = {}; go.countDown() }
        repo.qb.state.within(5_000, "the preparation to end") { it is QuickBurnFlow.State.Failed }
        var refused = repo.xtune.startImport(notAnInstaller())
        repeat(100) { if (refused == null) return@repeat; delay(10); refused = repo.xtune.startImport(notAnInstaller()) }
        assertEquals(null, refused)
    }
}
