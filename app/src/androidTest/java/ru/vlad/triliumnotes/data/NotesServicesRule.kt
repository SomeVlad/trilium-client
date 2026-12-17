package ru.vlad.triliumnotes.data

import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Workers look up the active session independently of the ViewModel. Restore it even if setup fails. */
class NotesServicesRule : TestWatcher() {
    private val instance = NotesServices::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previous: NotesServices? = null

    override fun starting(description: Description) {
        previous = instance.get(null) as NotesServices?
    }

    fun install(services: NotesServices?) = instance.set(null, services)

    override fun finished(description: Description) = install(previous)
}
