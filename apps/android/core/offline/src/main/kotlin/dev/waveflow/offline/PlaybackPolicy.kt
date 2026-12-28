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
    NON_CELLULAR,
    CELLULAR,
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
        Connection.NON_CELLULAR -> PlaybackDecision.PLAY_REMOTE
        Connection.CELLULAR -> PlaybackDecision.CONFIRM_DATA_USE
    }
}

/** 蜂窝网络需要用户对本次传输确认；离线模式和无网络不能被确认覆盖。 */
fun canDownload(connection: Connection, offline: Boolean, confirmed: Boolean = false): Boolean =
    !offline && when (connection) {
        Connection.NON_CELLULAR -> true
        Connection.CELLULAR -> confirmed
        Connection.UNAVAILABLE -> false
    }
