package com.tntmux

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation3.runtime.NavEntryDecorator

/** The owner of the ViewModel store of the navigation entry being composed. */
internal val LocalEntryViewModelStoreOwner =
    staticCompositionLocalOf<ViewModelStoreOwner> { error("Not in a navigation entry") }

/**
 * Gives each navigation entry a ViewModel store of its own, which clears when the entry leaves the
 * back stack. The stores live in a ViewModel of the Activity's store, so they outlive the
 * Activity's recreation and clear when it finishes.
 */
@Composable
internal fun <T : Any> rememberEntryViewModelStoreDecorator(): NavEntryDecorator<T> {
    val parent = LocalView.current.findViewTreeViewModelStoreOwner()!!
    return remember(parent) {
        val stores =
            ViewModelProvider(parent, viewModelFactory { initializer { EntryViewModelStores() } })[
                EntryViewModelStores::class.java]
        NavEntryDecorator(onPop = stores::clear) { entry ->
            CompositionLocalProvider(
                LocalEntryViewModelStoreOwner provides stores.owner(entry.contentKey),
            ) {
                entry.Content()
            }
        }
    }
}

/** The navigation entries' ViewModel stores, by each entry's content key. */
private class EntryViewModelStores : ViewModel() {
    private val owners = mutableMapOf<Any, ViewModelStoreOwner>()

    fun owner(contentKey: Any): ViewModelStoreOwner =
        owners.getOrPut(contentKey) {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }

    /** Clears the entry's store, if it has one: an entry that never composed has none. */
    fun clear(contentKey: Any) {
        owners.remove(contentKey)?.viewModelStore?.clear()
    }

    override fun onCleared() {
        owners.values.forEach { it.viewModelStore.clear() }
    }
}
