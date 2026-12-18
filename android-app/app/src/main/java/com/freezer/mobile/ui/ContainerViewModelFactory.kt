package com.freezer.mobile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import com.freezer.mobile.AppContainer
import com.freezer.mobile.FreezerApp

/**
 * Builds view models with the app's [AppContainer], without Hilt.
 *
 * Every screen does `viewModel(factory = containerFactory { HomeViewModel(it) })`.
 */
class ContainerViewModelFactory(
    private val build: (AppContainer) -> ViewModel,
) : ViewModelProvider.Factory {

    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        val application = extras[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
            ?: error("Application missing from CreationExtras")
        val container = FreezerApp.container(application)
        @Suppress("UNCHECKED_CAST")
        return build(container) as T
    }
}

fun containerFactory(build: (AppContainer) -> ViewModel): ViewModelProvider.Factory =
    ContainerViewModelFactory(build)
