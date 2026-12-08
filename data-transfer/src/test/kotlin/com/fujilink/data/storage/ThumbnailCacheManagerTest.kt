package com.fujilink.data.storage

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThumbnailCacheManagerTest {
    @Test
    fun memoryHitDiskHitAndDiskCapacityPreserveTheOriginalBytes() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(context.cacheDir, "fujilink-thumbnails")
        val jpeg = Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcp" +
                "LDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIy" +
                "MjIyMjIyMjIyMjIyMjIyMjL/wAARCAAIAAgDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAf/xAAUEAEAAAAAAAAA" +
                "AAAAAAAAAAAA/8QAFQEBAQAAAAAAAAAAAAAAAAAABAX/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIRAxEAPwCeAKYj/9k=",
        )
        try {
            val cache = ThumbnailCacheManager(context, jpeg.size.toLong())
            val bitmap = cache.getOrLoad("first-identity") { jpeg }
            assertSame(bitmap, cache.getOrLoad("first-identity") { error("expected a decoded memory hit") })

            val reopened = ThumbnailCacheManager(context, jpeg.size.toLong())
            reopened.getOrLoad("first-identity") { error("expected an original-byte disk hit") }
            val first = directory.listFiles()!!.single()
            assertContentEquals(jpeg, first.readBytes())
            first.setLastModified(1)
            reopened.getOrLoad("second-identity") { jpeg }
            assertEquals(false, first.exists())
            assertContentEquals(jpeg, directory.listFiles()!!.single().readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }
}
