package com.rokid.context.phone.ui.settings.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.work.library.ObjectLibrary
import com.rokid.context.work.library.ObjectOutcome
import com.rokid.context.work.mydetails.InMemoryKeys
import com.rokid.context.work.mydetails.KeystoreSecureStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

/** Where the Library keeps things and where it must not: the encrypted, backup-excluded folder only; never in an export, a log or the Ask debug view. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class)
class LibraryStorageRulesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    @Test fun objectsLiveInTheExcludedEncryptedFolderAndNowhereElse() = runBlocking {
        val before = ctx.filesDir.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()
        val lib = ObjectLibrary(KeystoreSecureStore(ctx, InMemoryKeys()), normalise = { it })
        val id = (lib.add("Fake lamp", "Furniture", "a note") as ObjectOutcome.Done).value
        lib.addPhoto(id, true) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        val created = (ctx.filesDir.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet() - before).map { File(it) }
        assertEquals(2, created.size)
        for (f in created) assertEquals(KeystoreSecureStore.DIR, f.parentFile!!.name)
        for (xml in listOf("backup_rules.xml", "data_extraction_rules.xml")) {
            val text = File(root, "phone/src/main/res/xml/$xml").readText()
            assertTrue("$xml excludes ${KeystoreSecureStore.DIR}", Regex("""<exclude\s+domain="file"\s+path="${KeystoreSecureStore.DIR}"\s*/>""").containsMatchIn(text))
        }
    }

    @Test fun noExportLogOrDebugViewTouchesTheLibrary() {
        val export = File(root, "services/orchestration/src/main/java/com/rokid/context/orchestration/MemoryExport.kt").readText()
        assertFalse("MemoryExport must not read the Library", Regex("ObjectLibrary|work\\.library|objects/|my_details|SecureStore").containsMatchIn(export))
        val sources = listOf("services/orchestration/src/main/java/com/rokid/context/work/library", "phone/src/main/java/com/rokid/context/phone/ui/settings/library")
            .flatMap { File(root, it).listFiles { f -> f.extension == "kt" }!!.toList() }
        assertTrue(sources.size >= 5)
        for (f in sources) assertFalse("${f.name} must not log", Regex("""PcLog|android\.util\.Log|\bLog\.[dviwe]\(|println\(|Timber""").containsMatchIn(f.readText()))
    }
}
