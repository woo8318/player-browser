package com.playerbrowser.app.data

import android.content.Context
import android.content.SharedPreferences
import java.time.LocalDate

/** Where in the app a [UsageFeature] lives — the section it is listed under. */
enum class UsageGroup(val label: String) {
    MENU("⋮ 메뉴"),
    BAR("주소창·하단 바"),
    LINK("링크 길게 누르기"),
    VIDEO("영상 길게 누르기"),
    TABS("탭 스위처"),
    FULLSCREEN("풀스크린 제스처"),
    PLAYER("내장 플레이어 제스처"),
    MEDIA("플레이어·다운로드·캐스트"),
    AUTO("자동으로 도는 기능")
}

/**
 * Every feature whose use is counted (v1.3.111). The list is the catalogue the
 * usage screen shows, so a feature nobody touched still appears — with zero.
 *
 * The enum NAME is the storage key: never rename an entry (its count would
 * start over). Removing a feature removes its entry; the stale keys it leaves
 * behind are simply never read again.
 */
enum class UsageFeature(val group: UsageGroup, val label: String) {
    MENU_NEW_TAB(UsageGroup.MENU, "새 탭"),
    MENU_DUPLICATE_TAB(UsageGroup.MENU, "탭 복제"),
    MENU_BOOKMARKS(UsageGroup.MENU, "즐겨찾기 목록"),
    MENU_HISTORY(UsageGroup.MENU, "방문 기록"),
    MENU_EXTERNAL_BROWSER(UsageGroup.MENU, "외부 브라우저로 열기"),
    MENU_BARE_WEBVIEW(UsageGroup.MENU, "순정 WebView로 열기 (진단)"),
    MENU_URL_RECOVERY(UsageGroup.MENU, "주소 복구 (URL 찾기)"),
    MENU_IMAGE_ORDER(UsageGroup.MENU, "이미지 번호순 정렬 / 되돌리기"),
    MENU_HIDE_ELEMENT(UsageGroup.MENU, "요소 숨기기 (영역 선택)"),
    MENU_HIDE_MANAGE(UsageGroup.MENU, "숨긴 요소 관리"),
    MENU_RESET_SITE(UsageGroup.MENU, "이 사이트 데이터 지우고 새로고침"),
    MENU_PLAY(UsageGroup.MENU, "플레이어로 재생"),
    MENU_CAST(UsageGroup.MENU, "Chromecast로 재생"),
    MENU_DOWNLOAD(UsageGroup.MENU, "영상 다운로드"),
    MENU_DOWNLOADS_LIST(UsageGroup.MENU, "다운로드 목록"),

    BAR_BOOKMARK_TOGGLE(UsageGroup.BAR, "즐겨찾기 추가/해제 (별 버튼)"),
    BAR_TAB_SWIPE(UsageGroup.BAR, "바를 밀어 탭 전환"),
    BAR_PLAY_FAB(UsageGroup.BAR, "떠 있는 ▶ 플레이어로 재생 버튼"),
    BAR_BACK_TO_PARENT(UsageGroup.BAR, "뒤로가기로 부모 탭 복귀"),

    LINK_NEW_TAB(UsageGroup.LINK, "새 탭에서 열기"),
    LINK_BACKGROUND_TAB(UsageGroup.LINK, "백그라운드 탭으로 열기"),
    LINK_COPY(UsageGroup.LINK, "링크 주소 복사"),
    LINK_HIDE_ELEMENT(UsageGroup.LINK, "요소 숨기기"),
    LINK_FORGET_VISITED(UsageGroup.LINK, "방문 표시 지우기"),

    VIDEO_PLAY(UsageGroup.VIDEO, "외부 플레이어로 재생"),
    VIDEO_INLINE(UsageGroup.VIDEO, "여기서 우리 플레이어로 재생"),
    VIDEO_DOWNLOAD(UsageGroup.VIDEO, "다운로드 (다 받고 보기)"),
    VIDEO_DOWNLOAD_PLAY(UsageGroup.VIDEO, "받으면서 바로 보기"),
    VIDEO_CAST(UsageGroup.VIDEO, "Chromecast로 재생"),
    VIDEO_COPY_URL(UsageGroup.VIDEO, "영상 주소 복사"),

    TABS_CARD_DUPLICATE(UsageGroup.TABS, "카드 메뉴 탭 복제"),
    TABS_GROUP_CREATE(UsageGroup.TABS, "그룹 만들기"),
    TABS_GROUP_MOVE(UsageGroup.TABS, "그룹으로 이동 / 그룹에서 빼기 (메뉴)"),
    TABS_GROUP_NEW_TAB(UsageGroup.TABS, "그룹 헤더 ＋ 새 탭"),
    TABS_GROUP_REORDER(UsageGroup.TABS, "그룹 순서 변경"),
    TABS_DRAG(UsageGroup.TABS, "카드를 끌어 이동·재정렬"),
    TABS_MULTI_SELECT(UsageGroup.TABS, "여러 탭 선택해 일괄 닫기·이동"),

    FS_VOLUME(UsageGroup.FULLSCREEN, "세로로 끌어 볼륨"),
    FS_BRIGHTNESS(UsageGroup.FULLSCREEN, "세로로 끌어 밝기"),
    FS_SEEK(UsageGroup.FULLSCREEN, "옆으로 밀어 ±10초"),
    FS_SWITCH(UsageGroup.FULLSCREEN, "두 손가락으로 영상 전환"),
    FS_ZOOM(UsageGroup.FULLSCREEN, "핀치 줌"),

    PLAYER_TAP_SEEK(UsageGroup.PLAYER, "두 번 탭 ±10초"),
    PLAYER_TAP_PAUSE(UsageGroup.PLAYER, "가운데 두 번 탭 재생/정지"),
    PLAYER_SWIPE_SEEK(UsageGroup.PLAYER, "옆으로 밀어 ±10초"),
    PLAYER_VOLUME(UsageGroup.PLAYER, "세로로 끌어 볼륨"),
    PLAYER_BRIGHTNESS(UsageGroup.PLAYER, "세로로 끌어 밝기"),
    PLAYER_ZOOM(UsageGroup.PLAYER, "핀치 줌"),

    MEDIA_PLAYER_OPENED(UsageGroup.MEDIA, "내장 플레이어 실행 (모든 경로 합계)"),
    MEDIA_DOWNLOAD_QUEUED(UsageGroup.MEDIA, "다운로드가 실제로 시작됨"),
    MEDIA_DOWNLOAD_WATCHED(UsageGroup.MEDIA, "다운로드 목록에서 재생"),
    MEDIA_CAST_SENT(UsageGroup.MEDIA, "Chromecast 전송 성공"),
    MEDIA_CAST_RELAYED(UsageGroup.MEDIA, "Chromecast 폰 중계로 전송"),
    MEDIA_PLAY_TO_CAST(UsageGroup.MEDIA, "재생이 연결된 TV 로 감 (Cast 연결 중)"),
    MEDIA_DOWNLOAD_CAST(UsageGroup.MEDIA, "다운로드 목록에서 TV 로 재생"),
    MEDIA_DOWNLOAD_RENAME(UsageGroup.MEDIA, "다운로드 이름 변경"),

    AUTO_INLINE(UsageGroup.AUTO, "우리 플레이어 자동 교체"),
    AUTO_RESUME_WEB(UsageGroup.AUTO, "이어보기 — 사이트 플레이어 (저장 위치가 있던 페이지)"),
    AUTO_RESUME_PLAYER(UsageGroup.AUTO, "이어보기 — 내장 플레이어"),
    AUTO_RESUME_CAST(UsageGroup.AUTO, "이어보기 — TV (Chromecast)"),
    AUTO_URL_RECOVERY(UsageGroup.AUTO, "주소 자동 복구 (숫자가 바뀐 주소로 이동)"),
    AUTO_IMAGE_ORDER(UsageGroup.AUTO, "이미지 자동 정렬 (순서를 실제로 바로잡은 페이지)"),
    AUTO_HIDE_PAGE(UsageGroup.AUTO, "숨긴 요소가 있는 사이트의 페이지 열기"),
    AUTO_VISITED_PAGE(UsageGroup.AUTO, "방문 표시 대상 사이트(숫자 도메인)의 페이지 열기")
}

data class UsageEntry(val feature: UsageFeature, val count: Int, val lastUsedAt: Long)

/** [since] = when counting began (epoch ms); [activeDays] = days the app was opened on. */
data class UsageSnapshot(val since: Long, val activeDays: Int, val entries: List<UsageEntry>)

/**
 * Counts how often each [UsageFeature] is used, so "which features can go" is
 * answered by numbers rather than memory (v1.3.111).
 *
 * On the device only — feature names and counts, never a URL or a title.
 * SharedPreferences like the other small stores ([WatchProgressStore],
 * [ElementHideStore]); a Room table would wipe bookmarks/history through
 * `fallbackToDestructiveMigration`.
 *
 * [hit] is called from the main thread and from the JS-bridge thread, hence
 * the lock around the read-modify-write. It swallows every failure: counting
 * must never break the feature being counted. Keep it out of per-request hot
 * paths (`shouldInterceptRequest`) — each hit is a preferences write.
 */
object UsageStats {
    private const val PREFS_NAME = "usage_stats"
    private const val KEY_SINCE = "since"
    private const val KEY_LAST_DAY = "last_day"
    private const val KEY_ACTIVE_DAYS = "active_days"
    private const val COUNT_PREFIX = "c:"
    private const val LAST_PREFIX = "t:"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val lock = Any()

    /** Call once from `Application.onCreate`. Does no disk read by itself. */
    fun attach(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun hit(feature: UsageFeature) {
        val p = prefs ?: return
        runCatching {
            synchronized(lock) {
                val countKey = COUNT_PREFIX + feature.name
                p.edit()
                    .putInt(countKey, p.getInt(countKey, 0) + 1)
                    .putLong(LAST_PREFIX + feature.name, System.currentTimeMillis())
                    .apply()
            }
        }
    }

    /**
     * Call when the app comes to the foreground. Starts the record on first
     * run and counts each calendar day once — the denominator that turns
     * "used 3 times" into "3 times in 20 days of use".
     */
    fun noteAppOpened() {
        val p = prefs ?: return
        runCatching {
            synchronized(lock) {
                val today = LocalDate.now().toString()
                val editor = p.edit()
                if (!p.contains(KEY_SINCE)) editor.putLong(KEY_SINCE, System.currentTimeMillis())
                if (p.getString(KEY_LAST_DAY, null) != today) {
                    editor.putString(KEY_LAST_DAY, today)
                        .putInt(KEY_ACTIVE_DAYS, p.getInt(KEY_ACTIVE_DAYS, 0) + 1)
                }
                editor.apply()
            }
        }
    }

    /** Every catalogued feature, used or not, in catalogue order. */
    fun snapshot(): UsageSnapshot {
        val p = prefs
        val now = System.currentTimeMillis()
        if (p == null) return UsageSnapshot(now, 0, UsageFeature.values().map { UsageEntry(it, 0, 0L) })
        return synchronized(lock) {
            UsageSnapshot(
                since = p.getLong(KEY_SINCE, now),
                activeDays = p.getInt(KEY_ACTIVE_DAYS, 0),
                entries = UsageFeature.values().map { f ->
                    UsageEntry(
                        feature = f,
                        count = p.getInt(COUNT_PREFIX + f.name, 0),
                        lastUsedAt = p.getLong(LAST_PREFIX + f.name, 0L)
                    )
                }
            )
        }
    }

    /** Starts the record over from now (today counts as the first day). */
    fun reset() {
        val p = prefs ?: return
        runCatching {
            synchronized(lock) {
                p.edit()
                    .clear()
                    .putLong(KEY_SINCE, System.currentTimeMillis())
                    .putString(KEY_LAST_DAY, LocalDate.now().toString())
                    .putInt(KEY_ACTIVE_DAYS, 1)
                    .apply()
            }
        }
    }
}
