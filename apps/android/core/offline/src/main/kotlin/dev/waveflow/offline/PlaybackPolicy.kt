package dev.waveflow.offline

data class MediaKey(
    val sourceId: String,
    val accountId: String,
    val itemId: String,
    val versionId: String,
)

enum class LocalCopy {
    ABSENT,
    INCOMPLETE,
    UNREADABLE,
    READY,
}

enum class Connection {
    UNAVAILABLE,
    UNMETERED_WIFI,
    OTHER,
}

enum class PlaybackIntent {
    PLAY,
    NEXT_ONLINE,
    NEXT_LOCAL,
    OFFLINE,
}

enum class PlaybackDecision {
    PLAY_LOCAL,
    PLAY_REMOTE,
    CONFIRM_DATA_USE,
    NOT_DOWNLOADED,
    DOWNLOAD_INCOMPLETE,
    FILE_UNREADABLE,
    NO_CONNECTION,
}

/** 按来源、账号、条目和文件版本查询本机副本；离线与本地连播都不探测网络。 */
fun selectPlayback(
    media: MediaKey,
    copies: Map<MediaKey, LocalCopy>,
    intent: PlaybackIntent,
    connection: () -> Connection,
): PlaybackDecision {
    when (copies[media] ?: LocalCopy.ABSENT) {
        LocalCopy.READY -> return PlaybackDecision.PLAY_LOCAL
        LocalCopy.INCOMPLETE -> return PlaybackDecision.DOWNLOAD_INCOMPLETE
        LocalCopy.UNREADABLE -> return PlaybackDecision.FILE_UNREADABLE
        LocalCopy.ABSENT -> {
            if (intent == PlaybackIntent.OFFLINE || intent == PlaybackIntent.NEXT_LOCAL) {
                return PlaybackDecision.NOT_DOWNLOADED
            }
        }
    }

    return when (connection()) {
        Connection.UNAVAILABLE -> PlaybackDecision.NO_CONNECTION
        Connection.UNMETERED_WIFI -> PlaybackDecision.PLAY_REMOTE
        Connection.OTHER -> PlaybackDecision.CONFIRM_DATA_USE
    }
}

/** 仅放行非计费 Wi-Fi；切网后必须重新判断，不继承在线播放的临时授权。 */
fun canDownload(connection: Connection, offline: Boolean): Boolean =
    !offline && connection == Connection.UNMETERED_WIFI
