package com.example.myapplication.agent.runtime.ipc

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RuntimeListenerRegistrationTest {
    @Test fun oneHundredLifecycleCyclesReleaseResourcesAfterSuccessRaceAndFailure() {
        var live = 0
        var peak = 0
        var opens = 0
        var closes = 0
        repeat(100) { index ->
            var handle: java.io.InputStream? = null
            lateinit var subscription: RuntimeListenerRegistration
            subscription = RuntimeListenerRegistration(
                link = {
                    handle = File.createTempFile("krono-listener", ".test").let {
                        val input = it.inputStream()
                        // Immediately unlink only on platforms where an open file allows it.
                        if (!it.delete()) it.deleteOnExit()
                        input
                    }
                    opens++
                    live++
                    peak = maxOf(peak, live)
                    when (index % 4) {
                        1 -> subscription.close()
                        2 -> throw IOException("synthetic binding failure")
                    }
                },
                unlink = {
                    if (handle != null) {
                        handle?.close()
                        handle = null
                        closes++
                        live--
                    }
                }
            )
            if (index % 4 == 3) subscription.close() // Cancellation before Binder links.
            assertEquals(index % 4 == 0, subscription.attach())
            subscription.close()
            subscription.close()
            assertEquals(0, live)
        }
        assertEquals(75, opens)
        assertEquals(75, closes)
        assertEquals(1, peak)
    }
}
