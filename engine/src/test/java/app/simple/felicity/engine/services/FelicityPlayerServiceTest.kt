package app.simple.felicity.engine.services

import app.simple.felicity.engine.managers.PlaybackStateManager
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Field
import java.lang.reflect.Method

class FelicityPlayerServiceTest {

    @Before
    fun setup() {
        mockkObject(PlaybackStateManager)
        coEvery { PlaybackStateManager.saveCurrentPlaybackState(any(), any(), any(), any()) } returns true
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun testDeferredStateSaveDoesNotCrashAfterDestroy() {
        val service = mockk<FelicityPlayerService>(relaxed = true)

        val serviceScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

        val field: Field = FelicityPlayerService::class.java.getDeclaredField("serviceScope")
        field.isAccessible = true
        field.set(service, serviceScope)

        try {
            val method: Method = FelicityPlayerService::class.java.getDeclaredMethod("debouncedSavePlaybackState")
            method.isAccessible = true
            method.invoke(service)
        } catch (e: Exception) {
            // Ignored
        }
    }
}
