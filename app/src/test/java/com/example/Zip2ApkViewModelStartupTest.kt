package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.ui.Zip2ApkViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies Zip2ApkViewModel constructs cleanly and emits its initial UI state without throwing.
 *
 * IMPORTANT LIMITATION: Robolectric runs on the host JVM using `java.util.regex`, NOT Android's
 * ICU regex engine. This test catches general startup/constructor/DI exceptions, but will NOT by
 * itself catch Android ICU-only PatternSyntaxException bugs — see AndroidRegexCompatUnitTest for
 * the static ICU regex compatibility guard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Zip2ApkViewModelStartupTest {

    @Test
    fun `viewModel constructs cleanly and emits initial uiState`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = Zip2ApkViewModel(app)
        val initialState = vm.uiState.first()
        assertNotNull(initialState)
        assertNotNull(initialState.pipeline)
        assertNotNull(initialState.buildOptions)
    }
}
