package ru.vlad.triliumnotes

import android.app.Application
import androidx.test.core.app.ApplicationProvider

internal val testApplication: Application
    get() = ApplicationProvider.getApplicationContext()
