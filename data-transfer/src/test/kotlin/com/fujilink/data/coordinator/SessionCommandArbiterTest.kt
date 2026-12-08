package com.fujilink.data.coordinator

import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionCommandArbiterTest {
    @Test
    fun transferBypassesOlderCatalogAndAllowsOnePreviewAtTheChunkBoundary() = runTest {
        val arbiter = SessionCommandArbiter(backgroundScope)
        val trace = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val busy = async {
            arbiter.submit(SessionPriority.CONTROL) { release.await() }
        }
        runCurrent()
        val catalog = async(start = CoroutineStart.UNDISPATCHED) {
            arbiter.submit(SessionPriority.CATALOG_LAZY, 1u) { trace += "catalog" }
        }
        val expired = async(start = CoroutineStart.UNDISPATCHED) {
            arbiter.submit(SessionPriority.CATALOG_LAZY, 2u) { error("expired thumbnail reached the wire") }
        }
        val batchFinished = CompletableDeferred<Unit>()
        val transfer = async {
            arbiter.duringTransferBatch {
                val blockOne = async(start = CoroutineStart.UNDISPATCHED) {
                    arbiter.submit(SessionPriority.TRANSFER_CHUNK) { trace += "chunk 1" }
                }
                val blockTwo = async(start = CoroutineStart.UNDISPATCHED) {
                    arbiter.submit(SessionPriority.TRANSFER_CHUNK) { trace += "chunk 2" }
                }
                blockOne.await()
                blockTwo.await()
                batchFinished.await()
            }
        }
        runCurrent()
        val preview = async(start = CoroutineStart.UNDISPATCHED) {
            arbiter.submit(SessionPriority.USER_PREVIEW) { trace += "preview" }
        }
        val control = async(start = CoroutineStart.UNDISPATCHED) {
            arbiter.submit(SessionPriority.CONTROL) { trace += "heartbeat" }
        }
        arbiter.retainCatalogRequests(setOf(1u))
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf("heartbeat", "chunk 1", "preview", "chunk 2"), trace)
        assertFailsWith<CatalogRequestExpired> { expired.await() }
        assertFalse(catalog.isCompleted)
        batchFinished.complete(Unit)
        transfer.await()
        catalog.await()
        control.await()
        busy.await()
        preview.await()
        assertEquals("catalog", trace.last())
        arbiter.shutdown()
    }

    @Test
    fun callerCancellationLeavesAnIssuedCommandOnTheWireUntilItsReply() = runTest {
        val arbiter = SessionCommandArbiter(backgroundScope)
        val release = CompletableDeferred<Unit>()
        val trace = mutableListOf<String>()
        val catalog = async {
            arbiter.submit(SessionPriority.CATALOG_LAZY, 1u) {
                trace += "catalog request"
                release.await()
                trace += "catalog reply"
            }
        }
        runCurrent()
        catalog.cancel()
        arbiter.retainCatalogRequests(emptySet())
        val download = async {
            arbiter.submit(SessionPriority.TRANSFER_CHUNK) { trace += "transfer request" }
        }
        runCurrent()
        assertEquals(listOf("catalog request"), trace)
        release.complete(Unit)
        download.await()
        assertEquals(listOf("catalog request", "catalog reply", "transfer request"), trace)
        arbiter.shutdown()
    }

    @Test
    fun commandsRunOnConfiguredWorkerContextRatherThanSubmittersMainDispatcher() = runBlocking {
        val callerThread = Thread.currentThread()
        val ioExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "fujilink-arbiter-io") }
        ioExecutor.asCoroutineDispatcher().use { workerDispatcher ->
            val arbiter = SessionCommandArbiter(this, workerDispatcher)
            try {
                val executedOn = arbiter.submit(SessionPriority.TRANSFER_CHUNK) { Thread.currentThread() }
                assertTrue(executedOn !== callerThread)
                assertEquals("fujilink-arbiter-io", executedOn.name)
            } finally {
                arbiter.shutdown()
            }
        }
    }
}
