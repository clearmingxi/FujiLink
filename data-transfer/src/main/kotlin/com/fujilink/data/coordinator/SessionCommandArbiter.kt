package com.fujilink.data.coordinator

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SessionPriority { CONTROL, TRANSFER_CHUNK, USER_PREVIEW, CATALOG_LAZY }

/** One worker owns ready-session commands. An issued command runs to a reply if its requester leaves. */
class SessionCommandArbiter(
    scope: CoroutineScope,
    workerContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val mutex = Mutex()
    private val queues = SessionPriority.entries.associateWith { ArrayDeque<Request<*>>() }
    private val work = Channel<Unit>(Channel.CONFLATED)
    private var activeBatches = 0
    private var previewTurn = false
    private var visibleCatalog: Set<UInt>? = null
    private var closed = false
    private val worker = scope.launch(workerContext) {
        try {
            for (signal in work) {
                while (true) {
                    val request = mutex.withLock { next() } ?: break
                    request.execute()
                }
            }
        } finally {
            withContext(NonCancellable) { stopAccepting() }
        }
    }

    suspend fun <T> submit(
        priority: SessionPriority,
        catalogHandle: UInt? = null,
        command: suspend () -> T,
    ): T {
        require(catalogHandle == null || priority == SessionPriority.CATALOG_LAZY)
        val request = Request(catalogHandle, command)
        mutex.withLock {
            if (closed || worker.isCompleted) throw ProtocolFailure(FailureReason.SESSION_LOST)
            if (!isVisible(catalogHandle)) throw CatalogRequestExpired()
            queues.getValue(priority).addLast(request)
            work.trySend(Unit)
        }
        try {
            return request.reply.await()
        } finally {
            if (!request.reply.isCompleted) {
                request.reply.cancel()
                withContext(NonCancellable) {
                    mutex.withLock { queues.getValue(priority).remove(request) }
                }
            }
        }
    }

    suspend fun retainCatalogRequests(visibleHandles: Set<UInt>?) {
        mutex.withLock {
            visibleCatalog = visibleHandles?.toSet()
            val catalog = queues.getValue(SessionPriority.CATALOG_LAZY)
            val expired = catalog.filterNot { isVisible(it.catalogHandle) }
            catalog.removeAll(expired.toSet())
            expired.forEach { it.reply.cancel(CatalogRequestExpired()) }
        }
    }

    suspend fun <T> duringTransferBatch(block: suspend () -> T): T {
        mutex.withLock { activeBatches++ }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    activeBatches--
                    if (activeBatches == 0) {
                        previewTurn = false
                        work.trySend(Unit)
                    }
                }
            }
        }
    }

    /** Reject pending work, then drain the one command that may already be on the wire. */
    suspend fun shutdown() = withContext(NonCancellable) {
        stopAccepting()
        worker.join()
    }

    private suspend fun stopAccepting() = mutex.withLock {
        if (closed) return@withLock
        closed = true
        work.close()
        for (queue in queues.values) {
            while (queue.isNotEmpty()) {
                queue.removeFirst().reply.completeExceptionally(ProtocolFailure(FailureReason.SESSION_LOST))
            }
        }
    }

    private fun isVisible(handle: UInt?): Boolean = handle == null || visibleCatalog?.contains(handle) != false

    private fun next(): Request<*>? {
        poll(SessionPriority.CONTROL)?.let { return it }
        // Give a tap one turn at the next chunk boundary. The following chunk gets its normal priority.
        if (activeBatches > 0 && previewTurn) {
            poll(SessionPriority.USER_PREVIEW)?.let {
                previewTurn = false
                return it
            }
        }
        poll(SessionPriority.TRANSFER_CHUNK)?.let {
            previewTurn = activeBatches > 0
            return it
        }
        poll(SessionPriority.USER_PREVIEW)?.let {
            previewTurn = false
            return it
        }
        return if (activeBatches == 0) poll(SessionPriority.CATALOG_LAZY) else null
    }

    private fun poll(priority: SessionPriority): Request<*>? {
        val queue = queues.getValue(priority)
        while (queue.isNotEmpty()) {
            val request = queue.removeFirst()
            if (!request.reply.isCancelled) return request
        }
        return null
    }

    private class Request<T>(val catalogHandle: UInt?, private val command: suspend () -> T) {
        val reply = CompletableDeferred<T>()

        suspend fun execute() {
            if (reply.isCancelled) return
            try {
                reply.complete(command())
            } catch (cancelled: CancellationException) {
                try {
                    currentCoroutineContext().ensureActive()
                    reply.cancel(cancelled)
                } finally {
                    reply.completeExceptionally(ProtocolFailure(FailureReason.SESSION_LOST))
                }
            } catch (failure: Exception) {
                reply.completeExceptionally(failure)
            } catch (failure: Error) {
                reply.completeExceptionally(failure)
                throw failure
            }
        }
    }
}

class CatalogRequestExpired : CancellationException("Catalog request left the viewport")
