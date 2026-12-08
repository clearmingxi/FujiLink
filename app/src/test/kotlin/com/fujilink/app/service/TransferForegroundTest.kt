package com.fujilink.app.service

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import com.fujilink.app.FujiLinkApplication
import com.fujilink.app.MainActivity
import com.fujilink.app.R
import com.fujilink.core.protocol.FakeFujiCamera
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.JobStatus
import com.fujilink.data.db.TransferJob
import com.fujilink.data.diag.DiagnosticStage
import com.fujilink.data.queue.TransferState
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FujiLinkApplication::class)
class TransferForegroundTest {
    @Test
    fun liveConnectionStartsUpdatesAndStopsTheActualForegroundService() {
        val app = RuntimeEnvironment.getApplication() as FujiLinkApplication
        val main = shadowOf(Looper.getMainLooper())
        val connection = app.container.data.connection
        val usb = FakeFujiCamera(mode = FakeFujiCamera.Mode.USB)
        val openAllowed = CompletableDeferred<Unit>()
        val scope = MainScope()
        scope.launch {
            connection.connectUsb("fixture", openTransport = {
                openAllowed.await()
                usb.connect()
            })
        }
        main.idle()
        val start = assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(ComponentName(app, FujiTransferForegroundService::class.java), start.component)
        val controller = Robolectric.buildService(FujiTransferForegroundService::class.java, start).create()
        try {
            shadowOf(app).denyPermissions(POST_NOTIFICATIONS)
            assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(POST_NOTIFICATIONS))
            controller.startCommand(0, 1)
            val service = controller.get()
            val shadow = shadowOf(service)
            val initial = assertNotNull(shadow.lastForegroundNotification)
            assertEquals(app.getString(R.string.notification_connecting), initial.extras.getCharSequence(Notification.EXTRA_TITLE))
            assertEquals(MainActivity::class.java.name, shadowOf(initial.contentIntent).savedIntent.component?.className)
            val manager = assertNotNull(app.getSystemService(NotificationManager::class.java))
            val channel = manager.getNotificationChannel(FujiTransferForegroundService.CHANNEL_ID)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)

            shadowOf(app).grantPermissions(POST_NOTIFICATIONS)
            openAllowed.complete(Unit)
            val updated = awaitMain(main) {
                shadowOf(manager).getNotification(FujiTransferForegroundService.NOTIFICATION_ID)
                    ?.takeIf {
                        it.extras.getCharSequence(Notification.EXTRA_TITLE) ==
                            app.getString(R.string.notification_connected_usb)
                    }
            }
            assertNotNull(updated)

            scope.launch { connection.onUsbDetached() }
            awaitMain(main) {
                (shadow.isStoppedBySelf &&
                    shadowOf(manager).getNotification(FujiTransferForegroundService.NOTIFICATION_ID) == null &&
                    connection.state.value is ConnectionState.Error).takeIf { it }
            }
            assertTrue(shadow.isStoppedBySelf)
            assertTrue(shadow.getNotificationShouldRemoved())
            assertNull(shadowOf(manager).getNotification(FujiTransferForegroundService.NOTIFICATION_ID))
            assertEquals(FailureReason.USB_DISCONNECTED, (connection.state.value as ConnectionState.Error).failure.reason)
            assertEquals(1, usb.closeWriteAttempts)
        } finally {
            controller.destroy()
            scope.cancel()
        }
    }

    @Test
    fun queueKeepsNoticeWhileActiveAndClearsItWhenTheWaitingBatchIsCancelled() {
        val disconnected = ConnectionState.Disconnected
        val done = fixtureJob("complete", JobStatus.COMPLETED)
        val active = fixtureJob("active", JobStatus.DOWNLOADING)
        val jobs = listOf(done, active)

        assertEquals(R.string.notification_preparing, transferNotice(disconnected, TransferState.Preparing("batch"), jobs)?.title)
        val running = assertNotNull(transferNotice(disconnected, TransferState.Running("batch", active.jobId, 256, 512, 2.41), jobs))
        assertEquals(R.string.notification_running, running.title)
        assertEquals(BatchProgress(1, 2, 75, 2.41), running.progress)
        assertTrue(running.canPause)
        assertTrue(running.canCancel)

        val waiting = TransferState.WaitingReconnect("batch")
        assertEquals(R.string.notification_reconnecting, transferNotice(disconnected, waiting, jobs)?.title)
        assertNull(transferNotice(disconnected, waiting, listOf(done, active.copy(status = JobStatus.CANCELLED))))
        assertNull(transferNotice(disconnected, TransferState.Paused("batch"), jobs))
        assertNull(transferNotice(ConnectionState.UsbAttached, TransferState.Idle, emptyList()))
    }

    @Test
    fun notificationActionsPauseAndCancelActiveBatch() {
        val app = RuntimeEnvironment.getApplication() as FujiLinkApplication
        val main = shadowOf(Looper.getMainLooper())
        val data = app.container.data
        val camera = FakeFujiCamera(
            files = mapOf(
                1u to FakeFujiCamera.CameraObject("DSCF0001.JPG", FakeFujiCamera.jpeg()),
                2u to FakeFujiCamera.CameraObject("DSCF0002.JPG", FakeFujiCamera.jpeg()),
            ),
            mode = FakeFujiCamera.Mode.USB,
        )
        val holdChunk = CompletableDeferred<Unit>()
        val scope = MainScope()
        val controller = Robolectric.buildService(FujiTransferForegroundService::class.java).create()
        try {
            shadowOf(app).grantPermissions(POST_NOTIFICATIONS)
            scope.launch {
                data.connection.connectUsb("fixture-actions", openTransport = {
                    val base = camera.connect()
                    object : PtpByteTransport by base {
                        override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
                            if (bytes.size >= 8 && bytes[6] == 0x1B.toByte() && bytes[7] == 0x10.toByte()) {
                                holdChunk.await()
                            }
                            base.writeAll(bytes, timeoutMs)
                        }
                    }
                })
            }
            main.idle()
            val ready = awaitMain(main) { data.connection.state.value as? ConnectionState.Ready }
            controller.startCommand(0, 1)
            val service = controller.get()
            val manager = assertNotNull(app.getSystemService(NotificationManager::class.java))

            scope.launch { data.queue.enqueue(ready, listOf(1u, 2u)) }
            val activeNotice = awaitMain(main) {
                shadowOf(manager).getNotification(FujiTransferForegroundService.NOTIFICATION_ID)
                    ?.takeIf { (it.actions?.size ?: 0) == 2 }
            }
            val titles = activeNotice.actions.orEmpty().map { it.title.toString() }
            assertEquals(listOf(app.getString(R.string.notification_pause), app.getString(R.string.notification_cancel)), titles)
            assertEquals(FujiTransferForegroundService.ACTION_PAUSE, shadowOf(activeNotice.actions[0].actionIntent).savedIntent.action)
            assertEquals(FujiTransferForegroundService.ACTION_CANCEL, shadowOf(activeNotice.actions[1].actionIntent).savedIntent.action)

            service.onStartCommand(Intent(app, FujiTransferForegroundService::class.java)
                .setAction(FujiTransferForegroundService.ACTION_PAUSE), 0, 2)
            awaitMain(main) { (app.container.foreground.notice.value?.canPause == false).takeIf { it } }
            holdChunk.complete(Unit)
            val pausedNotice = awaitMain(main) {
                if (data.queue.state.value !is TransferState.Paused) null
                else shadowOf(manager).getNotification(FujiTransferForegroundService.NOTIFICATION_ID)
                    ?.takeIf { (it.actions?.size ?: 0) == 1 }
            }
            assertEquals(listOf(app.getString(R.string.notification_cancel)), pausedNotice.actions.orEmpty().map { it.title.toString() })

            service.onStartCommand(Intent(app, FujiTransferForegroundService::class.java)
                .setAction(FujiTransferForegroundService.ACTION_CANCEL), 0, 3)
            awaitMain(main) { (app.container.foreground.notice.value?.canCancel == false).takeIf { it } }

            scope.launch { data.connection.onUsbDetached() }
            awaitMain(main) {
                (shadowOf(service).isStoppedBySelf &&
                    shadowOf(manager).getNotification(FujiTransferForegroundService.NOTIFICATION_ID) == null).takeIf { it }
            }
        } finally {
            if (!holdChunk.isCompleted) holdChunk.complete(Unit)
            controller.destroy()
            scope.cancel()
        }
    }

    private fun <T> awaitMain(main: org.robolectric.shadows.ShadowLooper, check: () -> T?): T {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            main.idleFor(Duration.ofMillis(50))
            check()?.let { return it }
            assertTrue(System.nanoTime() < deadline, "Timed out waiting for foreground service state")
            Thread.sleep(10)
        }
    }

    @Test
    fun blockedAndPermissionDeniedStartsBecomeStructuredDiagnosticEvents() {
        val stages = mutableListOf<DiagnosticStage>()
        assertFalse(startForegroundSafely({ stages += it }) { throw ForegroundServiceStartNotAllowedException("fixture") })
        assertFalse(startForegroundSafely({ stages += it }) { throw SecurityException("fixture") })
        assertTrue(startForegroundSafely({ stages += it }) { })
        assertEquals(listOf(DiagnosticStage.FOREGROUND_START_BLOCKED, DiagnosticStage.FOREGROUND_PERMISSION_DENIED), stages)
        val recovering = ConnectionState.Recovering(1, ProtocolFailure(FailureReason.TCP_DISCONNECTED))
        assertEquals(R.string.notification_reconnecting, transferNotice(recovering, TransferState.Idle, emptyList())?.title)
    }

    private fun fixtureJob(id: String, status: JobStatus) = TransferJob(
        jobId = id, batchId = "batch", cameraKey = "camera", transportMode = TransportMode.USB, sessionHandle = 1,
        storageId = 1, fileName = "$id.JPG", formatCode = 0x3801, expectedSize = 512, captureTime = "",
        captureTimeOrPrefixHash = "fixture", dedupFingerprint = id, status = status, partFilePath = "$id.part", createdAt = 0,
    )
}
