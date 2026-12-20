package com.arceusvault.keel.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetUnlockTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }
    private val unlock = Actions.datasetUnlock("tank/private", "correct horse")

    private fun failure(result: String) = unlock.failureIn(Json.parseToJsonElement(result))

    @Test
    fun `params match what pool dataset unlock expects`() {
        assertEquals(
            """["tank/private",{"recursive":true,"datasets":[{"name":"tank/private","passphrase":"correct horse"}]}]""",
            unlock.params.toString(),
        )
        assertEquals(listOf("DATASET_WRITE"), unlock.roles)
    }

    @Test
    fun `the passphrase stays out of the key and toString`() {
        assertFalse("correct horse" in unlock.key)
        assertFalse("correct horse" in unlock.toString())
        assertEquals(unlock.key, Actions.datasetUnlock("tank/private", "other").key)
    }

    @Test
    fun `a job that succeeded can still report a failed unlock`() {
        assertNull(failure("""{"unlocked":["tank/private"],"failed":{}}"""))
        assertNull(failure("""{"unlocked":["tank/private"],"failed":{"tank/private/own-key":{"error":"Missing key"}}}"""))
        assertEquals("wrong passphrase", failure("""{"unlocked":[],"failed":{"tank/private":{"error":"Invalid Key","skipped":[]}}}"""))
        assertEquals("mount path is not empty", failure("""{"unlocked":[],"failed":{"tank/private":"mount path is not empty"}}"""))
        assertEquals("the dataset is still locked", failure("""{"unlocked":[],"failed":{}}"""))
        assertEquals("the server didn't say whether it worked", unlock.failureIn(null))
    }

    @Test
    fun `a child is unlocked through its encryption root`() {
        assertEquals("tank/private", Dataset("tank/private/photos", encryptionRoot = "tank/private").unlockTarget)
        assertEquals("tank/private", Dataset("tank/private").unlockTarget)
    }

    @Test
    fun `the dataset list includes nested datasets`() = runTest {
        val server = DemoServer.load(File("src/main/assets/demo/server.json").readText(), backgroundScope)
        val names = TrueNasApi(server, json, JobTracker(server, backgroundScope)).datasets().map { it.name }
        assertTrue("got $names", names.containsAll(listOf("tank", "tank/media", "tank/media/movies", "tank/backups")))
    }

    private suspend fun TestScope.tryUnlock(api: TrueNasApi, passphrase: String): Throwable? {
        val run = backgroundScope.async { runCatching { api.perform(Actions.datasetUnlock("tank/backups", passphrase)) } }
        advanceTimeBy(10_000)
        return run.await().exceptionOrNull()
    }

    @Test
    fun `demo dataset stays locked on a bad passphrase and unlocks on a good one`() = runTest {
        val server = DemoServer.load(File("src/main/assets/demo/server.json").readText(), backgroundScope)
        val api = TrueNasApi(server, json, JobTracker(server, backgroundScope))
        suspend fun locked() = api.datasets().single { it.name == "tank/backups" }.locked
        assertTrue(locked())

        val error = tryUnlock(api, "short")
        assertTrue("got $error", error is ActionFailedException && error.message == "wrong passphrase")
        assertTrue(locked())

        assertNull(tryUnlock(api, "correct horse"))
        assertFalse(locked())
    }
}
