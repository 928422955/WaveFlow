package dev.waveflow.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive

internal suspend fun openOriginal(
    app: WaveFlowApp, movie: OnlineMovie, input: OnlineFile, handoff: VersionHandoff? = null,
): LocalPlayer {
    try {
        return coroutineScope {
            val captions = async(Dispatchers.IO) { app.library.captions.files(movie.uri) }
            val policy = async(Dispatchers.Default) { DecoderPolicy(app) }
            input.preparePlayback()
            val files = captions.await()
            val device = policy.await()
            ensureActive()
            LocalPlayer(app, movie.uri, null, files, input, movie.resumeAt, handoff = handoff, policy = device)
        }
    } catch (failure: Throwable) {
        input.close()
        throw failure
    }
}
