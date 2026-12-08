package com.fujilink.app

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import com.fujilink.core.protocol.FakeFujiCamera
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.feature.home.HomeViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FujiLinkApplication::class)
class MainActivityTest {
    @Test
    fun configurationChangeKeepsHomeViewModelAndTheLiveSession() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        val app = activity.get().application as FujiLinkApplication
        val data = app.container.data
        val factory = app.container.viewModelFactory
        val home = ViewModelProvider(activity.get(), factory)[HomeViewModel::class.java]
        val usb = FakeFujiCamera(mode = FakeFujiCamera.Mode.USB)
        val scope = MainScope()
        try {
            scope.launch { data.connection.connectUsb("fixture", openTransport = usb::connect) }
            shadowOf(Looper.getMainLooper()).idle()
            val ready = assertIs<ConnectionState.Ready>(data.connection.state.value)
            activity.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(data, (activity.get().application as FujiLinkApplication).container.data)
            assertSame(home, ViewModelProvider(activity.get(), factory)[HomeViewModel::class.java])
            assertEquals(ready, data.connection.state.value)
            assertEquals(0, usb.closeWriteAttempts)
        } finally {
            scope.launch { data.connection.disconnect() }
            shadowOf(Looper.getMainLooper()).idle()
            scope.cancel()
            activity.pause().stop().destroy()
        }
    }
}
