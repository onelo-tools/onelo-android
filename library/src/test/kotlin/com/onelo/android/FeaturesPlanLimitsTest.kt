package com.onelo.android

import com.onelo.android.internal.HttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.util.Collections

/**
 * #1386 — plan limits (`limits: {name: int}`) ride next to `features` in every
 * full snapshot (/resolve, SSE `connected` / `features_updated`, full /poll) and
 * are guarded by the same identity rules as the features.
 */
class FeaturesPlanLimitsTest {

    private val enabledA = mapOf("a" to mapOf("status" to "enabled"))

    private fun features(
        post: suspend (body: Map<String, Any?>) -> HttpResponse = {
            HttpResponse(200, mapOf("config_version" to 1, "features" to enabledA))
        },
        get: suspend (url: String) -> HttpResponse = { HttpResponse(200, mapOf("up_to_date" to true)) },
        sink: MutableList<Map<String, Any?>> = Collections.synchronizedList(mutableListOf()),
    ) = OneloFeatures(
        OneloConfig(publishableKey = "onelo_pk_live_abc", apiUrl = "https://example.test"),
        httpGet = { url, _ -> get(url) },
        httpPost = { _, body, _ -> sink += body; post(body) },
    )

    private fun frame(limits: Any?, version: Int = 2, includeLimits: Boolean = true): Map<String, Any?> = buildMap {
        put("config_version", version)
        put("features", enabledA)
        if (includeLimits) put("limits", limits)
    }

    /** Features bound to signed-out identity with `{projects: 50}` applied over SSE. */
    private fun withProjects50(): OneloFeatures {
        val f = features()
        f.bindIdentity(null)
        f.applySseSnapshot(frame(mapOf("projects" to 50), version = 1), null)
        assertEquals(50, f.getLimit("projects"))
        return f
    }

    @Test
    fun `resolve reads limits`() = runBlocking {
        val f = features(post = {
            HttpResponse(200, mapOf("config_version" to 1, "features" to enabledA, "limits" to mapOf("projects" to 50)))
        })
        f.bindIdentity("u1")
        f.resolve()
        assertEquals(50, f.getLimit("projects"))
        assertEquals(mapOf("projects" to 50), f.limits)
        assertTrue(f.feature("a").isEnabled())
    }

    @Test
    fun `sse connected and features_updated read limits`() {
        val f = features()
        f.bindIdentity("u1")
        f.applySseSnapshot(frame(mapOf("projects" to 50), version = 1), "u1")
        assertEquals(50, f.getLimit("projects"))
        f.applySseSnapshot(frame(mapOf("projects" to 100), version = 2), "u1")
        assertEquals(100, f.getLimit("projects"))
        assertEquals(mapOf("projects" to 100), f.limits)
    }

    @Test
    fun `full poll reads limits`() = runBlocking {
        val f = features(get = {
            HttpResponse(200, mapOf("config_version" to 3, "features" to enabledA, "limits" to mapOf("projects" to 50)))
        })
        f.bindIdentity("u1")
        f.poll()
        assertEquals(50, f.getLimit("projects"))
    }

    @Test
    fun `missing or non-object limits keep the last map`() {
        val f = withProjects50()
        f.applySseSnapshot(frame(null, includeLimits = false), null)
        assertEquals(50, f.getLimit("projects"))
        for (bad in listOf<Any?>(null, listOf(1, 2), 7, "x")) {
            f.applySseSnapshot(frame(bad), null)
            assertEquals("limits=$bad must keep the last map", 50, f.getLimit("projects"))
            assertTrue(f.feature("a").isEnabled())
        }
    }

    @Test
    fun `empty limits object clears the map`() {
        val f = withProjects50()
        f.applySseSnapshot(frame(emptyMap<String, Any?>()), null)
        assertTrue(f.limits.isEmpty())
        assertNull(f.getLimit("projects"))
    }

    @Test
    fun `only whole numbers within Int are accepted`() {
        val f = features()
        f.bindIdentity(null)
        f.applySseSnapshot(
            frame(
                mapOf(
                    "projects" to 50,
                    "seats" to "x",
                    "flag" to true,
                    "ratio" to 1.5,
                    "big" to 3.0,
                    "long" to 7L,
                    "decimal" to BigDecimal("4"),
                    "tooBig" to Long.MAX_VALUE,
                    "nested" to mapOf("a" to 1),
                    "nothing" to null,
                ),
            ),
            null,
        )
        assertEquals(mapOf("projects" to 50, "big" to 3, "long" to 7, "decimal" to 4), f.limits)
    }

    @Test
    fun `up_to_date never changes limits`() = runBlocking {
        val f = features(get = { HttpResponse(200, mapOf("config_version" to 1, "up_to_date" to true)) })
        f.bindIdentity(null)
        f.applySseSnapshot(frame(mapOf("projects" to 50), version = 1), null)
        f.applySseSnapshot(mapOf("config_version" to 1), null)
        assertEquals(50, f.getLimit("projects"))
        f.poll()
        assertEquals(mapOf("projects" to 50), f.limits)
    }

    @Test
    fun `a frame for another identity does not change limits`() {
        val f = features()
        f.bindIdentity("u1")
        f.applySseSnapshot(frame(mapOf("projects" to 50), version = 1), "u1")
        f.applySseSnapshot(frame(mapOf("projects" to 999), version = 2), "someone-else")
        f.applySseSnapshot(frame(mapOf("projects" to 999), version = 2), null)
        assertEquals(50, f.getLimit("projects"))
    }

    @Test
    fun `a late resolve for the previous identity does not leak limits`() = runBlocking {
        val sink = Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
        val gateA = CompletableDeferred<HttpResponse>()
        val f = features(sink = sink, post = { body ->
            if (body["userId"] == "A") gateA.await()
            else HttpResponse(200, mapOf("config_version" to 3, "features" to enabledA, "limits" to mapOf("projects" to 5)))
        })
        val loadA = async(kotlinx.coroutines.Dispatchers.IO) { f.load("A") }
        while (sink.none { it["userId"] == "A" }) Thread.sleep(5)
        f.load("B")
        gateA.complete(HttpResponse(200, mapOf("config_version" to 3, "features" to enabledA, "limits" to mapOf("projects" to 50))))
        loadA.await()

        assertEquals("A's late limits must not reach B", 5, f.getLimit("projects"))
        f.stopPolling()
    }

    @Test
    fun `identity change and invalidateCache clear limits`() {
        val f = features()
        f.bindIdentity("A")
        f.applySseSnapshot(frame(mapOf("projects" to 50), version = 1), "A")
        f.bindIdentity("B")
        assertTrue("B must not see A's limits", f.limits.isEmpty())

        f.applySseSnapshot(frame(mapOf("projects" to 60), version = 1), "B")
        f.bindIdentity(null)
        assertTrue("sign-out must drop B's limits", f.limits.isEmpty())
        assertNull(f.getLimit("projects"))

        f.applySseSnapshot(frame(mapOf("projects" to 70), version = 1), null)
        assertEquals(70, f.getLimit("projects"))
        f.invalidateCache()
        assertTrue(f.limits.isEmpty())
    }

    @Test
    fun `returned limits cannot mutate SDK state`() {
        val f = withProjects50()
        val returned = f.limits
        runCatching {
            @Suppress("UNCHECKED_CAST")
            (returned as MutableMap<String, Int>)["projects"] = 1
        }
        val copy = returned.toMutableMap().apply { put("projects", 2) }
        assertEquals(2, copy["projects"])
        assertEquals(50, f.getLimit("projects"))
        assertEquals(mapOf("projects" to 50), f.limits)
    }

    @Test
    fun `a limits-only change bumps updates`() {
        val f = withProjects50()
        val before = f.updates.value
        f.applySseSnapshot(frame(mapOf("projects" to 100), version = 3), null)
        assertTrue("updates must tick on a limits-only change", f.updates.value > before)
    }
}
