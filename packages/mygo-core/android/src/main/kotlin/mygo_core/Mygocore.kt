// The mygocore package's Kotlin: what it declares, implemented on Android
// (Mygocore.asuka.kt, beside it, is what asuka platform generate writes).
//
// Nothing here throws across the Asuka boundary: CallResult methods answer
// coded, sanitized failures, the rest an empty value (the generated glue
// would otherwise drop the message, or swallow a CancellationException).
package mygo_core

import mygo_core.auth.AuthManager
import mygo_core.auth.QrExport
import mygo_core.player.PlayerController
import mygo_core.runtime.BatteryKeepAlive
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.LocalImport
import mygo_core.runtime.ShareAppLinks
import mygo_core.runtime.TrackDownloader
import mygo_core.ui.HapticBridge
import mygo_core.ui.ImageGallerySave
import mygo_core.ui.LyricsShareCard
import mygo_core.ui.MyGoAmbientBackdropImpl
import mygo_core.ui.MyGoFlowBackdropImpl
import mygo_core.ui.MyGoArtworkFrameImpl
import mygo_core.ui.MyGoIconImpl
import mygo_core.ui.MyGoLoadingIndicatorImpl
import mygo_core.ui.MyGoLyricsViewImpl
import mygo_core.ui.MyGoPlayButtonImpl
import mygo_core.ui.MyGoWavySeekbarImpl
import mygo_core.ui.MyGoWindowStageImpl
import mygo_core.ui.ThemePalette
import mygo_core.ui.WindowPolish

private class KotlinMyGoHost : MyGoHost {
    init {
        // mygo-music://auth-complete is consumed natively (see AuthManager).
        AuthManager.installAuthCompleteWatcher()
        // Monet for native popups / dialogs, scrollbar-free horizontal scrollers and
        // the API 24–26 opaque navigation bar, for every activity from here on.
        WindowPolish.install()
    }

    override suspend fun init(appVersion: String, language: String, memoryLimitBytes: Long): CallResult =
        BridgeCoordinator.init(appVersion, language, memoryLimitBytes)

    override fun setLanguage(language: String) = BridgeCoordinator.setLanguage(language)
    override fun setHttpProxy(proxyUrl: String): CallResult = BridgeCoordinator.setHttpProxy(proxyUrl)
    override fun setGithubToken(token: String) = BridgeCoordinator.setGithubToken(token)
    override suspend fun discover(): CallResult = BridgeCoordinator.discover()
    override fun listPlugins(): String = BridgeCoordinator.listPlugins()

    override suspend fun call(pluginId: String, method: String, paramsJson: String): CallResult =
        BridgeCoordinator.call(pluginId, method, paramsJson)

    override fun headersFor(pluginId: String, url: String, kind: String): String =
        BridgeCoordinator.headersFor(pluginId, url, kind)

    override fun getSetting(pluginId: String, key: String): String = BridgeCoordinator.getSetting(pluginId, key)

    override suspend fun setSetting(pluginId: String, key: String, value: String): CallResult =
        BridgeCoordinator.setSetting(pluginId, key, value)

    override suspend fun grantProcess(pluginId: String, granted: Boolean): CallResult =
        BridgeCoordinator.grantProcess(pluginId, granted)

    override suspend fun reloadPlugin(pluginId: String): CallResult = BridgeCoordinator.reloadPlugin(pluginId)
    override suspend fun removePlugin(pluginId: String): CallResult = BridgeCoordinator.removePlugin(pluginId)

    override suspend fun resolveArtwork(pluginId: String, url: String, sizePx: Long): String =
        // Room queue covers: `lt-art:` refs resolve only inside the active room's art/ dir.
        if (pluginId == "lt") mygo_core.listen.ListenPrefetch.resolveDisplay(url) else BridgeCoordinator.resolveArtwork(pluginId, url, sizePx)

    override suspend fun startSignIn(pluginId: String): CallResult = AuthManager.startSignIn(pluginId)

    override suspend fun cancelSignIn(pluginId: String, attemptId: String): Boolean =
        AuthManager.cancelSignIn(pluginId, attemptId)

    override fun resumeWebSignIn(pluginId: String): Boolean = AuthManager.resumeWebSignIn(pluginId)
    override fun currentSignInState(pluginId: String): SignInSessionState = AuthManager.currentSignInState(pluginId)
    override fun clearSignInState(pluginId: String) = AuthManager.clearSignInState(pluginId)

    override suspend fun watchSignInSessions(onState: (SignInSessionState) -> kotlin.Unit) =
        AuthManager.watchSignInSessions(onState)

    override suspend fun watchPluginReloads(onSnapshotJson: (String) -> kotlin.Unit) =
        BridgeCoordinator.watchPluginReloads(onSnapshotJson)

    override fun supportsIsolatedWebSignIn(): Boolean = AuthManager.supportsIsolatedWebSignIn()

    override suspend fun exportQrPng(size: Long, modules: List<Boolean>): CallResult = QrExport.export(size, modules)

    override fun themeTokens(): ThemeTokens = ThemePalette.resolveThemeTokens()

    override suspend fun extractAlbumPalette(artworkPath: String, dark: Boolean): AlbumPalette =
        ThemePalette.extractAlbumPalette(artworkPath, dark)

    override fun haptic(kind: String) = HapticBridge.triggerGlobal(kind)

    override fun polishWindow() = WindowPolish.polishWindow()

    override fun prepareThemeTransition() = WindowPolish.prepareThemeTransition()

    override fun animatorDurationScale(): Double = ThemePalette.animatorDurationScale()

    override fun appVersion(): String = BridgeCoordinator.appVersion()

    override suspend fun checkAppUpdate(force: Boolean, includePrerelease: Boolean): CallResult =
        BridgeCoordinator.checkAppUpdate(force, includePrerelease)

    override suspend fun startAppUpdateDownload(
        version: String,
        downloadUrl: String,
        checksumUrl: String,
        assetName: String,
    ): CallResult = BridgeCoordinator.startAppUpdateDownload(version, downloadUrl, checksumUrl, assetName)

    override fun cancelAppUpdateDownload() = BridgeCoordinator.cancelAppUpdateDownload()

    override fun installDownloadedAppUpdate(openSettingsIfDenied: Boolean): CallResult =
        BridgeCoordinator.installDownloadedAppUpdate(openSettingsIfDenied)

    override fun currentAppUpdateDownload(): AppUpdateDownloadState = BridgeCoordinator.currentAppUpdateDownload()

    override suspend fun watchAppUpdateDownload(onState: (AppUpdateDownloadState) -> kotlin.Unit) =
        BridgeCoordinator.watchAppUpdateDownload(onState)

    override fun openExternalUrl(url: String): Boolean = BridgeCoordinator.openExternalUrl(url)

    override fun isBatteryOptimizationIgnored(): Boolean =
        BatteryKeepAlive.isOptimizationIgnored(BridgeCoordinator.context)

    override fun openBatteryOptimizationSettings(): Boolean =
        BatteryKeepAlive.openSettings(BridgeCoordinator.context)

    override fun isShareAppLinkEnabled(): Boolean =
        ShareAppLinks.isEnabled(BridgeCoordinator.context)

    override fun openShareAppLinkSettings(): Boolean =
        ShareAppLinks.openSettings(BridgeCoordinator.context)
}

fun makeMyGoHost(): MyGoHost = KotlinMyGoHost()

private class KotlinMyGoMarket : MyGoMarket {
    override suspend fun searchCommunity(query: String, page: Long): CallResult =
        BridgeCoordinator.searchCommunity(query, page)

    override suspend fun refreshCommunity(query: String, page: Long): CallResult =
        BridgeCoordinator.refreshCommunity(query, page)

    override suspend fun checkUpdate(pluginId: String): CallResult = BridgeCoordinator.checkUpdate(pluginId)
    override suspend fun fetchRepo(repo: String): CallResult = BridgeCoordinator.fetchRepo(repo)
    override suspend fun openLocal(path: String): CallResult = BridgeCoordinator.openLocal(path)
    override suspend fun pickLocalPlugin(): CallResult = LocalImport.pick()

    override suspend fun confirmInstall(pendingId: String, dataMode: Long): CallResult =
        BridgeCoordinator.confirmInstall(pendingId, dataMode)

    override fun discardPending(pendingId: String) = BridgeCoordinator.discardPending(pendingId)
}

fun makeMyGoMarket(): MyGoMarket = KotlinMyGoMarket()

private class KotlinMyGoPlayer : MyGoPlayer {
    override suspend fun setQueueAndPlay(tracks: List<QueueTrack>, startIndex: Long, quality: String): CallResult =
        PlayerController.setQueueAndPlay(tracks, startIndex, quality)

    override suspend fun enqueueNext(track: QueueTrack): CallResult = PlayerController.enqueueNext(track)
    override suspend fun appendToQueue(tracks: List<QueueTrack>): CallResult = PlayerController.appendToQueue(tracks)
    override suspend fun removeFromQueue(itemId: String): CallResult = PlayerController.removeFromQueue(itemId)
    override suspend fun playItem(itemId: String): CallResult = PlayerController.playItem(itemId)
    override suspend fun getQueue(): QueueSnapshot = PlayerController.getQueue()
    override fun play() = PlayerController.play()
    override fun pause() = PlayerController.pause()
    override fun seekTo(positionMs: Long) = PlayerController.seekTo(positionMs)
    override suspend fun skipNext(): CallResult = PlayerController.skipNext()
    override suspend fun skipPrev(): CallResult = PlayerController.skipPrev()
    override suspend fun stepQueue(delta: Long, itemId: String): CallResult = PlayerController.stepQueue(delta, itemId)
    override fun setRepeatMode(mode: String) = PlayerController.setRepeatMode(mode)
    override fun setShuffle(enabled: Boolean) = PlayerController.setShuffle(enabled)
    override fun setQuality(quality: String) = PlayerController.setQuality(quality)
    override fun setVolume(volume: Double) = PlayerController.setVolume(volume)
    override fun currentState(): PlaybackState = PlayerController.currentState()

    override suspend fun watchState(onState: (PlaybackState) -> kotlin.Unit) =
        PlayerController.watchState(onState)

    override suspend fun insertIntoQueue(track: QueueTrack, index: Long): CallResult =
        PlayerController.insertIntoQueue(track, index)

    override fun setFadeEnabled(enabled: Boolean) = PlayerController.setFadeEnabled(enabled)
    override fun setCrossfadeMs(ms: Long) = PlayerController.setCrossfadeMs(ms)
    override fun setNormalizeEnabled(enabled: Boolean) = PlayerController.setNormalizeEnabled(enabled)
    override fun syncLikedState(pluginId: String, trackId: String, liked: Boolean, known: Boolean) =
        PlayerController.syncLikedState(pluginId, trackId, liked, known)

    override fun currentAudioOutput(): AudioOutputDevice = PlayerController.currentAudioOutput()

    override suspend fun watchAudioOutput(onDevice: (AudioOutputDevice) -> kotlin.Unit) =
        PlayerController.watchAudioOutput(onDevice)

    override fun openAudioOutputSwitcher(): Boolean = PlayerController.openAudioOutputSwitcher()
}

fun makeMyGoPlayer(): MyGoPlayer = KotlinMyGoPlayer()

private class KotlinMyGoDownload : MyGoDownload {
    override fun downloadDirLabel(): String = TrackDownloader.downloadDirLabel()
    override fun isCustomDownloadDir(): Boolean = TrackDownloader.isCustomDownloadDir()
    override suspend fun pickDownloadDir(): CallResult = TrackDownloader.pickDownloadDir()
    override fun resetDownloadDir(): String = TrackDownloader.resetDownloadDir()

    override suspend fun enqueue(track: QueueTrack, quality: String): CallResult =
        TrackDownloader.enqueue(track, quality)

    override fun cancel(downloadId: String) = TrackDownloader.cancel(downloadId)
    override fun clearFinished() = TrackDownloader.clearFinished()

    override suspend fun deleteDownload(downloadId: String, deleteFile: Boolean): CallResult =
        TrackDownloader.deleteDownload(downloadId, deleteFile)

    override fun listDownloads(): List<DownloadItem> = TrackDownloader.listDownloads()

    override suspend fun watchDownloads(onItems: (List<DownloadItem>) -> kotlin.Unit) =
        TrackDownloader.watchDownloads(onItems)

    override suspend fun offlineLyrics(downloadId: String): String = try {
        TrackDownloader.offlineLyrics(downloadId)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (t: Throwable) {
        ""
    }
}

fun makeMyGoDownload(): MyGoDownload = KotlinMyGoDownload()

private class KotlinMyGoListen : MyGoListen {
    override suspend fun createRoom(signalUrl: String): CallResult = PlayerController.createListenRoom(signalUrl)
    override suspend fun joinRoom(joinUrl: String, signalUrl: String): CallResult = PlayerController.joinListenRoom(joinUrl, signalUrl)
    override suspend fun diagnoseListenServer(signalUrl: String): CallResult =
        mygo_core.listen.ListenDiagnostics.run(BridgeCoordinator.context, signalUrl)
    override suspend fun leaveRoom(): CallResult = PlayerController.leaveListenRoom()
    override suspend fun setGuestPolicy(policy: String): CallResult = PlayerController.setListenGuestPolicy(policy)
    override suspend fun pickNow(track: QueueTrack): CallResult = PlayerController.pickInListenRoom(track)
    override suspend fun appendBatch(tracks: List<QueueTrack>): CallResult = PlayerController.appendBatchInListenRoom(tracks)
    override fun setNickname(nickname: String) = PlayerController.setListenNickname(nickname)
    override fun currentState(): ListenState = PlayerController.currentListenState()
    override suspend fun watchState(onState: (ListenState) -> kotlin.Unit) = PlayerController.watchListenState(onState)
}

fun makeMyGoListen(): MyGoListen = KotlinMyGoListen()

private class KotlinMyGoLyricsShare : MyGoLyricsShare {
    override suspend fun renderCard(card: LyricsCard): CallResult = LyricsShareCard.render(card)
    override suspend fun saveToGallery(path: String): CallResult = ImageGallerySave.save(path)
}

fun makeMyGoLyricsShare(): MyGoLyricsShare = KotlinMyGoLyricsShare()

fun makeMyGoWavySeekbar(events: MyGoWavySeekbarEvents): MyGoWavySeekbar = MyGoWavySeekbarImpl(events)

fun makeMyGoPlayButton(events: MyGoPlayButtonEvents): MyGoPlayButton = MyGoPlayButtonImpl(events)

fun makeMyGoLyricsView(events: MyGoLyricsViewEvents): MyGoLyricsView = MyGoLyricsViewImpl(events)

fun makeMyGoWindowStage(events: MyGoWindowStageEvents): MyGoWindowStage = MyGoWindowStageImpl(events)

fun makeMyGoLoadingIndicator(events: MyGoLoadingIndicatorEvents): MyGoLoadingIndicator = MyGoLoadingIndicatorImpl(events)

fun makeMyGoIcon(events: MyGoIconEvents): MyGoIcon = MyGoIconImpl(events)

fun makeMyGoAmbientBackdrop(events: MyGoAmbientBackdropEvents): MyGoAmbientBackdrop = MyGoAmbientBackdropImpl(events)

fun makeMyGoFlowBackdrop(events: MyGoFlowBackdropEvents): MyGoFlowBackdrop = MyGoFlowBackdropImpl(events)

fun makeMyGoArtworkFrame(events: MyGoArtworkFrameEvents): MyGoArtworkFrame = MyGoArtworkFrameImpl(events)
