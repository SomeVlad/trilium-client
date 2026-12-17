package ru.vlad.triliumnotes

import android.app.Application
import androidx.lifecycle.ViewModelStore
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

class ConnectionLanguageTest {
    @get:Rule val main = MainDispatcherRule()
    private lateinit var app: Application
    private val models = ViewModelStore()
    private var previousLanguage: String? = null
    private lateinit var session: File
    private var createdSessionFixture = false

    @Before fun prepare() {
        app = testApplication
        previousLanguage = AppLanguage.preference(app)
        session = File(app.filesDir, "session.encrypted")
        check(!session.exists()) { "This test requires an empty synthetic application" }
        AppLanguage.select(app, "ru")
    }

    @After fun clean() {
        models.clear()
        if (createdSessionFixture) session.delete()
        AppLanguage.select(app, previousLanguage)
    }

    private fun model() = ConnectionViewModel(app).also { models.put("connection", it) }

    @Test fun changingLanguageRetranslatesAnExistingSignInFailure() {
        val model = model()
        await { !model.state.value.restoring }
        model.connect("invalid-address", "synthetic-password", false, false)
        await { model.state.value.error != null }
        assertTrue(model.state.value.error!!.startsWith("Укажите"))
        AppLanguage.select(app, "en")
        model.refreshLanguage()
        assertTrue(model.state.value.error!!.startsWith("Enter the full server address"))
        assertFalse(model.state.value.error!!.contains("synthetic-password"))
        assertFalse(model.state.value.storageFailed)
        assertNull(model.state.value.services)
    }

    @Test fun changingLanguageRetainsTheStorageFailureAndOriginalFile() {
        val original = byteArrayOf(1, 2, 3)
        session.writeBytes(original)
        createdSessionFixture = true
        val model = model()
        await { !model.state.value.restoring }
        assertTrue(model.state.value.storageFailed)
        assertTrue(model.state.value.error!!.startsWith("Не удалось открыть"))
        AppLanguage.select(app, "en")
        model.refreshLanguage()
        assertTrue(model.state.value.storageFailed)
        assertTrue(model.state.value.error!!.startsWith("Could not open secure sign-in storage"))
        assertArrayEquals(original, session.readBytes())
    }

    private fun await(condition: () -> Boolean) = main.await(condition) {
        "Connection state did not settle"
    }
}
