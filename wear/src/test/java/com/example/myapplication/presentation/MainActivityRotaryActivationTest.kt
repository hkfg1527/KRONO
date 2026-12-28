package com.example.myapplication.presentation

import android.view.KeyEvent as AndroidKeyEvent
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityRotaryActivationTest {
    @Test
    fun activationKeysRemainUnconsumedWhenRotaryBusHasNoActivationConsumer() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val owner = "test-compose-activation"
        RotaryBus.acquire(owner)

        try {
            assertFalse(RotaryBus.hasActivationConsumer)
            listOf(AndroidKeyEvent.KEYCODE_ENTER, AndroidKeyEvent.KEYCODE_DPAD_CENTER).forEach { keyCode ->
                assertFalse(
                    "MainActivity must delegate unhandled keyCode=$keyCode when no activation consumer exists",
                    activity.dispatchKeyEvent(AndroidKeyEvent(AndroidKeyEvent.ACTION_DOWN, keyCode)),
                )
            }
        } finally {
            RotaryBus.release(owner)
            controller.pause().stop().destroy()
        }
    }
}
