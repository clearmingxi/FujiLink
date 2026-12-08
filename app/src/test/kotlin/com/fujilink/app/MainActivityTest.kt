package com.fujilink.app

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import com.fujilink.app.navigation.popViewer
import com.fujilink.app.navigation.shouldClearViewerRequest
import com.fujilink.core.protocol.FakeFujiCamera
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.feature.gallery.GalleryViewModel
import com.fujilink.feature.home.HomeViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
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
        val gallery = ViewModelProvider(activity.get(), factory)[GalleryViewModel::class.java]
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
            assertSame(gallery, ViewModelProvider(activity.get(), factory)[GalleryViewModel::class.java])
            assertEquals(ready, data.connection.state.value)
            assertEquals(0, usb.closeWriteAttempts)
        } finally {
            scope.launch { data.connection.disconnect() }
            shadowOf(Looper.getMainLooper()).idle()
            scope.cancel()
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun viewerBackPopsOnlyToGalleryAndNeverPopsGalleryTwice() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val nav = NavHostController(activity.get())
            nav.navigatorProvider.addNavigator(ComposeNavigator())
            nav.graph = nav.createGraph(startDestination = "home") {
                composable("home") {}
                composable("gallery") {}
                composable("viewer") {}
            }
            nav.navigate("gallery")
            nav.navigate("viewer")
            assertEquals("viewer", nav.currentBackStackEntry?.destination?.route)

            assertTrue(nav.popViewer())
            assertEquals("gallery", nav.currentBackStackEntry?.destination?.route)
            assertTrue(shouldClearViewerRequest("gallery", nav.currentBackStackEntry?.destination?.route))
            assertFalse(nav.popViewer())
            assertEquals("gallery", nav.currentBackStackEntry?.destination?.route)
            assertFalse(shouldClearViewerRequest("viewer", "viewer"))
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
