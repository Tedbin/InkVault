package com.inkvault

import android.net.Uri
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.inkvault.core.ui.rememberHaptics
import com.inkvault.feature.reader.ReaderScreen
import com.inkvault.feature.reader.ReaderViewModel
import com.inkvault.remote.core.REMOTE_URI_SCHEME
import com.inkvault.remote.core.RemoteReadingQueue
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The reader: shown in the unified OverlaySheet (over Library or Remote Browse), or as
 * READER_ROUTE for a book launched directly from an external intent.
 */
@Composable
internal fun ReaderDestination(
    uri: Uri,
    readerVm: ReaderViewModel,
    vm: ShellViewModel,
    open: (Uri) -> Unit,
    onSettings: () -> Unit,
    isExiting: Boolean = false,
    onBack: (() -> Unit)? = null,
    onChromeVisibleChanged: ((Boolean) -> Unit)? = null,
) {
    val readerScope = rememberCoroutineScope()
    val advanceInFlight = remember { AtomicBoolean(false) }
    val haptics = rememberHaptics()
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val navigateBack: () -> Unit = onBack ?: { back?.onBackPressed() }
    var finished by remember(uri) { mutableStateOf<Finished?>(null) }
    val prevRemote = remember(uri) {
        if (uri.scheme == REMOTE_URI_SCHEME) RemoteReadingQueue.previousOf(uri.toString()) else null
    }
    val nextRemote = remember(uri) {
        if (uri.scheme == REMOTE_URI_SCHEME) RemoteReadingQueue.nextOf(uri.toString()) else null
    }
    LaunchedEffect(readerVm) { readerVm.leave.collect { navigateBack() } }
    Box(Modifier.fillMaxSize()) {
        ReaderScreen(
            uri = uri,
            vm = readerVm,
            onSettings = onSettings,
            onBack = navigateBack,
            isExiting = isExiting,
            onChromeVisibleChanged = onChromeVisibleChanged,
            onPrevBook = prevRemote?.let { target -> { open(Uri.parse(target)) } },
            onNextBook = nextRemote?.let { target -> { open(Uri.parse(target)) } },
            onFinished = {
                advanceFromReader(readerScope, vm, open, readerVm.ui.value.bookId, advanceInFlight)
                readerScope.launch {
                    if (finished == null && !vm.autoAdvances()) {
                        haptics.confirm()
                        finished = Finished(vm.nextBook(readerVm.ui.value.bookId, onlyWhenAutoAdvancing = false))
                    }
                }
            },
        )
        EndOfBookCard(
            finished,
            onNext = { next -> open(bookUri(next.path)) },
            onLibrary = {
                finished = null
                navigateBack()
            },
            onDismiss = { finished = null },
        )
    }
}
