package com.playerbrowser.app.player

enum class DownloadStatus { QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED, REMOVING }

/** UI-facing snapshot of one download. Deliberately free of Media3 types. */
data class DownloadEntry(
    val id: String,
    val url: String,
    /** What the list shows: the user's name for it when there is one. */
    val title: String,
    /** The page title it was queued with. */
    val originalTitle: String,
    val pageUrl: String,
    val status: DownloadStatus,
    val percent: Float,
    val bytesDownloaded: Long,
    val contentLength: Long,
    val updatedAt: Long,
    val mime: String?,
    /** Why it failed, when it is failed and the reason was recorded. */
    val failure: DownloadFailure? = null
)
