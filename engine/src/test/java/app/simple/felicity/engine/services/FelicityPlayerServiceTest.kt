package app.simple.felicity.engine.services

import android.os.Looper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit

/**
 * Pins the #204 regression: a debounced state save must not touch the player
 * after the media session has been torn down.
 *
 * The service is allocated without running its constructor — that would load the
 * native audio engine, which is unavailable to host-side JVM tests — and is left
 * without an initialized player. That is exactly the state in which the original
 * crash happened. Both the direct and the trailing-debounce entry points are
 * invoked, and any coroutine failure is captured instead of being swallowed.
 */
@RunWith(RobolectricTestRunner::class)
class FelicityPlayerServiceTest {

    private lateinit var service: FelicityPlayerService
    private val failures = mutableListOf<Throwable>()

    @Before
    fun setUp() {
        service = allocateWithoutConstructor()

        val scope = CoroutineScope(
                Dispatchers.Main.immediate + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
                    failures.add(throwable)
                }
        )
        field("serviceScope").set(service, scope)
    }

    @After
    fun tearDown() {
        failures.clear()
    }

    @Test
    fun `direct save is skipped when no player is available`() {
        invoke("savePlaybackStateToDatabase")
        shadowOf(Looper.getMainLooper()).idle()

        assertNoPlayerFailure()
    }

    @Test
    fun `debounced save is skipped when no player is available`() {
        invoke("debouncedSavePlaybackState")
        shadowOf(Looper.getMainLooper()).idleFor(1_001L, TimeUnit.MILLISECONDS)

        assertNoPlayerFailure()
    }

    @Test
    fun `track that never played is not counted when it completes`() {
        field("sessionAudioHash").set(service, 1L)

        FelicityPlayerService::class.java
            .getDeclaredMethod("finalizeSession", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(service, true)

        assertFalse(field("sessionPlayRecorded").getBoolean(service))
        assertFalse(field("sessionCompleteRecorded").getBoolean(service))
    }

    private fun assertNoPlayerFailure() {
        assertTrue("Debounced save must not touch a released player: $failures", failures.isEmpty())
    }

    private fun field(name: String): Field {
        return FelicityPlayerService::class.java.getDeclaredField(name).apply { isAccessible = true }
    }

    private fun invoke(name: String) {
        val method: Method = FelicityPlayerService::class.java.getDeclaredMethod(name)
        method.isAccessible = true
        method.invoke(service)
    }

    private fun allocateWithoutConstructor(): FelicityPlayerService {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(theUnsafe, FelicityPlayerService::class.java) as FelicityPlayerService
    }
}
