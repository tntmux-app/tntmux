package com.tntmux.core.testing

import androidx.datastore.core.DataStore
import com.tntmux.core.model.SavedHost
import kotlinx.coroutines.flow.MutableStateFlow

val stateHost = SavedHost("state-host", "Alpha", "old-host", user = "user")

class InMemoryDataStore<T>(initial: T) : DataStore<T> {
    private val mutable = MutableStateFlow(initial)
    override val data = mutable
    val value: T
        get() = mutable.value

    override suspend fun updateData(transform: suspend (T) -> T): T {
        val next = transform(value)
        mutable.value = next
        return next
    }
}

inline fun <reified T : Throwable> stateExpect(action: () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}

suspend inline fun <reified T : Throwable> stateExpectSuspend(action: suspend () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}
