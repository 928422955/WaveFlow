package dev.waveflow.offline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackPolicyTest {
    private val episode = MediaKey("nas", "alice", "s1e3", "original")

    /** 已下载的影片不等待网络判定，含在线续播入口。 */
    @Test
    fun readyFileAlwaysWins() {
        for (intent in PlaybackIntent.entries) {
            val choice = selectPlayback(episode, mapOf(episode to LocalCopy.READY), intent) {
                error("本机文件不应查询网络")
            }
            assertEquals(PlaybackDecision.PLAY_LOCAL, choice)
        }
    }

    /** 连播缺集或版本不匹配时，不能借用其他账号、来源或剪辑的文件。 */
    @Test
    fun localPlaybackNeverFetchesMissingEpisodes() {
        val copies = mapOf(
            episode.copy(itemId = "s1e2") to LocalCopy.READY,
            episode.copy(accountId = "bob") to LocalCopy.READY,
            episode.copy(sourceId = "other") to LocalCopy.READY,
            episode.copy(versionId = "short") to LocalCopy.READY,
        )
        for (intent in listOf(PlaybackIntent.OFFLINE, PlaybackIntent.NEXT_LOCAL)) {
            val choice = selectPlayback(episode, copies, intent) {
                error("缺集时不得自动回源")
            }
            assertEquals(PlaybackDecision.NOT_DOWNLOADED, choice)
        }
    }

    /** 即使在线，下载中或已损坏的文件也不能静默切换为串流。 */
    @Test
    fun invalidLocalFilesRequireExplicitAction() {
        val cases = mapOf(
            LocalCopy.INCOMPLETE to PlaybackDecision.DOWNLOAD_INCOMPLETE,
            LocalCopy.UNREADABLE to PlaybackDecision.FILE_UNREADABLE,
        )
        for ((copy, expected) in cases) {
            val choice = selectPlayback(episode, mapOf(episode to copy), PlaybackIntent.PLAY) {
                error("本机副本异常需先告知用户")
            }
            assertEquals(expected, choice)
        }
    }

    /** 在线起播与在线连播均重新检查流量，不沿用上一集的决定。 */
    @Test
    fun remotePlaybackChecksEachConnection() {
        for (intent in listOf(PlaybackIntent.PLAY, PlaybackIntent.NEXT_ONLINE)) {
            assertEquals(
                PlaybackDecision.NO_CONNECTION,
                selectPlayback(episode, emptyMap(), intent) { Connection.UNAVAILABLE },
            )
            assertEquals(
                PlaybackDecision.CONFIRM_DATA_USE,
                selectPlayback(episode, emptyMap(), intent) { Connection.CELLULAR },
            )
            assertEquals(
                PlaybackDecision.PLAY_REMOTE,
                selectPlayback(episode, emptyMap(), intent) { Connection.NON_CELLULAR },
            )
        }
    }

    /** 下载拒绝计费热点、移动网络、非 Wi-Fi 及离线状态。 */
    @Test
    fun downloadRequiresUnmeteredWifi() {
        assertTrue(canDownload(wifi = true, unmetered = true, cellular = false, offline = false))
        assertFalse(canDownload(wifi = true, unmetered = false, cellular = false, offline = false))
        assertFalse(canDownload(wifi = false, unmetered = true, cellular = false, offline = false))
        assertFalse(canDownload(wifi = false, unmetered = true, cellular = true, offline = false))
        assertFalse(canDownload(wifi = true, unmetered = true, cellular = true, offline = false))
        assertFalse(canDownload(wifi = true, unmetered = true, cellular = false, offline = true))
    }
}
