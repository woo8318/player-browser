# CLAUDE.md

Player Browser — Android WebView 기반 브라우저. URL 탐색 + 동영상 제스처 + 내장 Media3 플레이어(스트림 추출 → 네이티브 재생, 인라인 교체, 플로팅 재생 버튼, 영상 롱프레스 메뉴) + 영상 오프라인 다운로드(HLS, 받으면서 보기, 이름 변경, 실패 코드) + 이어보기 + 즐겨찾기/방문기록 + 도메인 숫자 무관 방문 링크 표시 + 웹툰 이미지 번호순 정렬 + 요소 숨기기(사이트별 영속) + 멀티탭(썸네일 갤러리/그룹/드래그/스와이프 전환/탭별 히스토리/복제) + 광고 차단 + 쿠키 배너 자동 거부 + SNI 우회 + 프라이빗 DNS(DoH) + URL 숫자 복구 + 링크 롱프레스 메뉴 + 캡차 흐름 보호 + Chromecast(폰 중계 — 다운로드본도 TV 로, TV 이어보기) + 자체 업데이트 + 크래시 로깅 + 기능 사용 기록. 현재 버전: v1.3.116.

**이 문서는 규칙과 구조만 담는다.** 판별 조사 서사(어떤 로그로 어떤 가설을 세웠는지)는 `docs/HISTORY.md` 에 있다 — 같은 증상이 재발하거나 예전 판단을 뒤집을 때만 그 항목을 찾아 읽는다.

## 빌드 / 배포

- **빌드:** Gradle 8.7 + Kotlin 1.9.24 + AGP 8.5.2, JDK 17. `compileSdk=34`, `minSdk=26`, `targetSdk=34`
- **앱 ID:** `com.playerbrowser.app` (debug는 `.debug` suffix)
- **버전:** `app/build.gradle.kts`의 `versionCode` / `versionName` 직접 수정
- **로컬 빌드:** `./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`. 로컬 wrapper 없음 — 필요하면 `gradle wrapper --gradle-version 8.7`
- **CI:** push 시 debug APK 빌드, `v*` 태그 push 시 GitHub Release 생성(최신 3개 유지). **CI 가 debug APK 를 그대로 릴리스한다** — `BuildConfig.DEBUG` 분기는 사용자 기기에서도 참이다.

## 디렉터리 구조

```
app/src/main/
  assets/video_gestures.js        # 제스처 JS + initInlinePlayer(PBInline 보고/take·release) + initBodySniff(fetch/XHR 응답 앞 512B 판별 → PBPlayer.onStreamBody) + initFullscreenFit(풀스크린 영상 contain 최대화) + initResume + initExternalPlayer(영상 롱프레스) + initStallWatch(8초 무진행이면 대신 탐색, `[stall:net|buf #n]`/`[stall:giveup]` 토스트)
  assets/visited_links.js         # 방문 링크 표시 (함수 표현식 `(<js>)(hashes, siteKey)`, 'use strict' 클로저)
  assets/image_order.js           # 웹툰 이미지 번호순 정렬/되돌리기 (`(<js>)(mode, 기대 호스트)`, 노드 복제 없이 이동)
  assets/element_picker.js        # 요소 숨기기 피커 `window.__pbPicker` (start/startAt/widen/narrow/confirm/exit), 끌기·탭·롱프레스·두 손가락 스크롤
  res/layout/inline_player_view.xml # 인라인 오버레이 PlayerView — surface_type=texture_view (SurfaceView 는 Compose clipToBounds 에 안 잘림)
  java/com/playerbrowser/app/
    MainActivity.kt               # 단일 액티비티(AppCompatActivity 필수) + Compose, CastSessionBridge attach/detach, onStart 에서 DownloadCenter.resumeInterrupted
    PlayerBrowserApp.kt           # Application — CrashRecorder.install 최우선 / ChallengeDetector.attach / EnvSpoofSwitch.attach / 스위치 옵저버 / Cast init
    cast/CastSessionBridge.kt     # 세션 lifecycle + castNow(폰 중계 준비 → 로드, 실패 시 원본 주소 직접 전송) + `onConnected` 훅 + 원격 로드/재생 실패 코드 토스트 `[cast:…]`/`[relay:…]` + 수락 뒤 "TV 가 폰에 접속 못 함" 폴백(`[relay:unreached]`) + TV 이어보기(시작 위치 전달, 10초마다 위치 저장)
    cast/relay/                   # 폰 중계 (v1.3.112) — TV 가 폰에서 받아간다
      RelayHttp.kt / HlsRelayRewriter.kt / RelayServer.kt # **순수 JVM**: 요청·Range·응답 헤더(CORS), 재생목록 주소 치환 + 변형 필터, 서명된 주소만 받는 LAN 서버(세션 4개)
      CastRelay.kt                # LAN IPv4 찾기 + 헤더 사다리 사전 확인 + 읽기 전용 다운로드 캐시를 먼저 읽는 업스트림 + `prepare`(전송마다 새 서버)/`stop`/`stats`/`requests`
      CastRelayService.kt         # 중계 중 포그라운드 서비스(mediaPlayback): 웨이크락/Wi-Fi 락, 알림 "중계 중지", 자체 세션 리스너 + 60초 감시
    cast/VideoStreamSniffer.kt    # 스트림 후보 (호스트별 최대 12): detectMime(URL) / observeResponseMime(Content-Type + Referer·Origin 캡처) / observeContent(본문 판별) / matching·current·all / dumpMisses(진단)
    data/                         # Room(Bookmark/History) + SharedPreferences 영속화: TabPersistence(탭·그룹 JSON), TabWebStateStore(탭별 saveState Bundle → filesDir/tabstate), WatchProgressStore(이어보기), ElementHideStore(요소 숨기기 규칙, validSelector), UsageStats(기능 사용 기록 — UsageFeature 목록 + 횟수·마지막 사용일)
    network/
      AdBlocker.kt                # host suffix + URL 패턴 → 빈 204. 메인 프레임은 절대 차단 안 함
      CookieBannerKiller.kt       # 컨센트 배너 Reject 클릭 + CSS 숨김 JS
      SniBypassClient.kt / FragmentingSocketFactory.kt # ClientHello 조각화. OkHttp 클라이언트 (fragment × followRedirects) 4개
      DohClient.kt / DohProvider.kt # RFC 8484 DoH, TTL 캐시 + 동시조회 합류 + 공유 클라이언트
      *Switch.kt                  # volatile 토글 미러 (hot path 에서 DataStore suspend 회피): AdBlock/CookieBanner/SniBypass/PrivateDns/EnvSpoof/VisitedLink/InlinePlayer/BodySniff/Resume/LinkNewTab
      UrlRecovery.kt              # 접속 실패 시 URL 숫자 증감 후보 프로브 → 자동 이동 / 수동 findAlternative
      ChallengeDetector.kt        # 챌린지 요청 판별(가로채기 금지) + 호스트 격리(등록 도메인 계열, 디스크 영속) + probe/probeTitle
      ChallengeCookies.kt         # cf 쿠키 만료 (resetAll 은 챌린지 시작 전 한 곳에서만)
      UserAgentSpoof.kt           # WebView UA 표식(`; wv`/`Version/4.0`/`Build/`) 제거 + Sec-CH-UA 브랜드 정합 + X-Requested-With 제거
      CookieFlusher.kt / TabTitlePrefetcher.kt / ProxyManager.kt / NetworkSettings*.kt / CrashRecorder.kt / DebugLog.kt(링버퍼 500)
    ui/
      RootNavigation.kt           # 네비 그래프 + webStates/thumbnails/InlinePlayerController 소유(네비게이션을 살아남아야 하는 상태) + ON_STOP 에 saveAll/flush
      BrowserScreen.kt            # 상단(주소+즐겨찾기+Cast+⋮) + WebView 호스트 + 하단 바 + 후보 해석 람다(playCandidate/downloadCandidate/castCandidate/reportNoStream) + 인라인 오버레이 배치
      BrowserWebView.kt           # buildBrowserWebView / WebViewClient(intercept 체인, onPageFinished 주입) / WebChromeClient(풀스크린, onPermissionRequest=DRM만, 위치 즉시 거부, 팝언더 드롭) / GestureCapturingFrame / 링크 롱프레스 메뉴
      InlinePlayerController.kt / InlinePlayerOverlay.kt # 인라인 교체 상태 머신 + Media3 오버레이 (rect 람다, TextureView)
      FullscreenZoom.kt / FullscreenGestureHud.kt # 핀치 줌(View 변환) / 네이티브 HUD — WebView 풀스크린과 내장 플레이어가 같이 쓴다
      SystemEdgeGuard.kt          # "시스템 가장자리에서 시작한 터치인가" — 풀스크린 프레임과 내장 플레이어의 공용 판정
      BrowserViewModel.kt         # 탭·그룹·부모-자식·현재 URL/제목·즐겨찾기·업데이트 상태
      TabSwitcher.kt / TabDragAndDrop.kt / TabSwipeGesture.kt / TabThumbnailStore.kt
      BareWebViewActivity.kt      # 순정 WebView 진단 창 (설정 3개만, 훅·주입·브리지 없음)
      ElementHideUi.kt / DownloadsScreen.kt / SettingsScreen.kt / DebugLogScreen.kt / UsageStatsScreen.kt(설정 → 기능 사용 기록) / BookmarksScreen.kt / HistoryScreen.kt / UpdateDialog.kt / ErrorPage.kt
    update/                       # GitHub Releases 조회(403/429 시 API 없는 폴백) + PackageInstaller 세션 설치 + UpdateInstallReceiver
    player/
      VideoPlayerActivity.kt      # Media3 전용 플레이어: Referer/Cookie/UA 주입, 이어보기, 다운로드 캐시 읽기, onPlayerError 로깅 + 재시도 사다리 attempt 0~2
      PlayerGestureView.kt        # 내장 플레이어의 터치 전담(v1.3.116): 탭=컨트롤 토글, 더블탭 ±10초/재생·정지, 옆으로 밀어 ±10초, 세로 밝기/볼륨, 핀치 줌 — PlayerView 의 overlay 프레임(컨트롤러 아래)에 들어간다
      DownloadCenter.kt / VideoDownloadService.kt # DownloadManager + SimpleCache(NoOpCacheEvictor), HLS 는 DownloadHelper, 다운로드별 다운로더(`OwnHeaderDownloaderFactory` — 자기 페이지 헤더 재부착), 실패 리스너, 포그라운드 서비스(받는 동안 웨이크락/Wi-Fi 락), 사용자가 준 이름(prefs `titles`)
      DownloadEntry.kt            # 목록용 스냅샷(`DownloadEntry`/`DownloadStatus`) — Media3 타입 없음
      DownloadFailure.kt          # 다운로드 실패 예외 분류(`[dl:<코드> <진행>% <분>m]`) + 기록(prefs `video_download_failures`) — Media3 는 실패 예외를 한 번 넘기고 버린다
    web/
      WebAssetLoader.kt / IframeScriptInjector.kt(cross-origin iframe HTML 에 JS prepend) / BrowserEnvPatch.kt(document-start 환경 정규화)
      ChildFrameGestureInjector.kt  # 자식 프레임 제스처 JS — `addDocumentStartJavaScript` 등록(네트워크 무관). 최상위는 즉시 반환, 챌린지 호스트/경로/제목 제외, `DOMContentLoaded` 실행. 격리 페이지 iframe 의 유일한 경로 (v1.3.105)
      ResumeBridge.kt(PBResume) / PlayerBridge.kt(PBPlayer: openVideo, onStreamBody) / InlinePlayerBridge.kt(PBInline + InlinePlayerCommands)
      VisitedLinkMarker.kt / VisitedLinkKeys.kt(사이트 키·페이지 키·cyrb53 해시, JS 와 비트 단위 대응, android 무의존)
      ImageOrderFixer.kt / ElementHider.kt(+ ElementPickerCommands) / UrlUtils.kt
```

## 작업 방식 (모델 역할 분담)

메인 세션은 Fable(`/model claude-fable-5-1`)이 설계·판단·마무리(버전 bump → README/CLAUDE.md(+필요 시 `docs/HISTORY.md`) → 커밋 → `v1.3.x` 태그 푸시)를 맡는다. **구현·검토를 누가 하는지는 메인이 작업 크기로 고르고, 요청을 받은 첫 줄에 "이 건은 ②로 갑니다" 처럼 한 줄로 알린다.** 사용자는 다르게 하고 싶을 때만 "①로 해" 식으로 바꾼다.

| | 작업 | 흐름 | 이유 |
|---|---|---|---|
| ① | 사소한 수정 — 한두 파일, 규칙 위반 위험 없음(문구·상수·토스트 코드·설정 항목) | **메인 혼자** | 핸드오프 비용이 작업보다 크다 |
| ② | 보통 기능 — 파일 몇 개, 아래 규칙 항목에 닿음 | **메인 구현 → `opus-reviewer` 검토** | 속도 거의 그대로, 검토 이득은 가져간다 |
| ③ | 큰 기능·위험 영역 — 파일 5개 이상, JS+Kotlin 양쪽, 캡차/인터셉트 체인/인라인 플레이어 상태 머신 | **메인 계획 → `sonnet-dev` 구현 → `opus-reviewer` 검토** | 토큰이 많이 나가는 구간이라 Sonnet 단가가 의미 있고, 메인 컨텍스트도 지킨다 |

- **계획:** ②③ 모두 메인이 건드릴 파일과 관련 규칙까지 적은 **구체적 계획**을 먼저 쓴다. ③ 은 그 계획을 그대로 `sonnet-dev` 프롬프트로 넘긴다 — 서브에이전트는 넘겨준 프롬프트만 알고 시작한다.
- **`sonnet-dev`** (`.claude/agents/sonnet-dev.md`) — 계획대로만 구현. 버전/커밋/문서는 안 건드림.
- **`opus-reviewer`** (`.claude/agents/opus-reviewer.md`) — diff 를 계획과 대조, 아래 규칙 체크리스트, CRITICAL/HIGH 직접 수정. (전역 `code-reviewer` 는 Edit 권한이 없어 안 씀)
- 판단이 애매하면 한 단계 위(②↔③)로 — 검토를 빼는 쪽보다 붙이는 쪽이 싸다(실기기 테스트 한 바퀴가 가장 비싼 비용이다).

## 검증

- **테스트 인프라 없음.** 컴파일은 CI, 동작은 사용자가 실기기(S24)에서 확인. 로그는 대부분 받을 수 없다 — 그래서 실패 지점마다 **대괄호 코드 토스트**(`[tiny]`/`[error:… http=403]`/`[cast:load:…]`/`[dl:http:403 62% 47m]`)를 띄우고 사용자가 코드만 알려주는 방식으로 진단한다. 새 실패 분기를 만들면 코드를 붙일 것.
- JS 자산은 `node --check` + 필요 시 jsdom. `VisitedLinkKeys` 는 JVM 에서 컴파일해 JS 와 대조 가능.
- 폰 중계의 순수 JVM 세 파일은 `debug-tools/relay-harness/run.sh <kotlinc lib 경로>` 로 로컬 검증한다(kotlinc 1.9.24 로 컴파일 → 루프백에서 가짜 업스트림으로 실제 HTTP 요청, 마지막 줄 `N checks, 0 failed`). 그 세 파일을 고치면 반드시 다시 돌릴 것.
- 다운로드 실패 분류기(`player/DownloadFailure.kt`)는 `debug-tools/download-failure-check/run.sh <kotlinc lib 경로> "<의존성 클래스패스>"` 로 검증한다 — 실제 Media3 예외 객체를 만들어 코드·호스트·문구를 확인한다(마지막 줄 `N checks, 0 failed`). 순수 JVM 이 아니라 media3·guava·coroutines 와 **실행 가능한** android jar(robolectric `android-all`)가 클래스패스에 있어야 한다.
- 충돌: 설정 → 디버그 로그 상단 "충돌 기록" (`filesDir/crashes/`).

## 핵심 규칙 (“잡지 말 것”)

각 항목의 배경 서사는 `docs/HISTORY.md` 의 같은 제목 항목에 있다.

### 앱 뼈대
- `MainActivity` 는 **`AppCompatActivity`** 여야 한다 — Cast `MediaRouteButton` 이 `getSupportFragmentManager()` 를 쓴다(아니면 버튼 누르는 순간 크래시). 앱 테마도 `Theme.AppCompat.*`.
- `CrashRecorder.install` 은 기존 핸들러를 체이닝한다 — 끊지 말 것. `onRenderProcessGone` 은 반드시 `true` 반환.
- WebView 생성 시점에 읽히는 값(예: `EnvSpoofSwitch`)은 DataStore 비동기 미러를 기다릴 수 없다 — 동기 SharedPreferences 미러 + `attach()` 를 `onCreate` 에서 먼저.
- 상태 소유: WebView 콜백 람다는 `BrowserScreen` 이 네비게이션으로 빠져도 살아 있다 — 콜백이 쓰는 상태(`InlinePlayerController`, `webStates`, `thumbnails`)는 `RootNavigation` 에 둔다. WebView 콜백 안 토스트는 `applicationContext`.
- 탭 제목(`state.currentTitle`)은 **`onPageFinished` 에서만** 바뀌고 주소는 `onPageStarted` 에서 바뀐다 — 광고·iframe 이 많은 영상 페이지는 로딩이 끝나기 한참 전에 스트림이 잡힌다. **영상·즐겨찾기에 붙이는 제목은 `BrowserScreen.pageTitle()`**(`WebView.getTitle()`, 비어 있으면 상태 값)로 읽을 것(v1.3.115 — 새 영상이 이전 페이지 제목으로 저장됐다). `getTitle()` 은 Kotlin getter 라 챌린지 페이지에서도 안전하다. 페이지 주소(Referer·이어보기 키)는 종전대로 `state.currentUrl` — 제목 때문에 주소까지 `getUrl()` 로 바꾸지 말 것(`ResumeBridge` 키와 어긋난다).
- 이름 있는 인자로 넘기는 람다의 암묵 라벨은 **호출한 함수 이름**이다 — `onError = onError@{ … }` 처럼 명시 라벨을 쓰고 지우지 말 것.

### 인터셉트 체인 (`shouldInterceptRequest`)
- 순서: 격리 게이트 둘 → `VideoStreamSniffer.observe` → `AdBlocker` → `SniBypassClient.intercept`(응답에서 `observeResponseMime`) → `IframeScriptInjector.process`.
- 격리 게이트: 요청 호스트가 격리 계열이면 스니퍼 관찰만 하고 `null`; 페이지 호스트(`view.tag`)가 격리 계열이고 **메인 프레임이 아니면** 스니퍼 + AdBlocker 만 거치고 `null`. `view.tag` 는 `onPageStarted` 에서만 바뀌므로 메인 프레임 판정에는 쓰지 말 것(이전 페이지 호스트).
- **스니퍼는 항상 AdBlock 앞** — 뒤에 두면 차단된 스트림 주소를 영영 못 본다. 격리 페이지에서도 `observe` 는 남길 것(빼면 재생 버튼/다운로드가 안 뜬다).
- `onPageFinished` 주입(제스처 JS·광고 CSS·쿠키배너·방문 링크·이미지 정렬·요소 숨기기)은 전부 `!onChallenge` 블록 안. `onChallenge` = 챌린지 창 60초 ∨ `isChallengeTitle(view.title)`. 예외 하나: 창 때문에만 건너뛰었고(제목 평범·비어 있지 않음) 뒤이은 `probeTitle` 이 통과로 창을 닫았으면 같은 `injectPageScripts` 를 한 번 더 부른다(v1.3.105 — 통과 직후 첫 페이지가 통째로 빠졌다). 그 조건에서 `!titleChallenge`·창 재확인을 빼지 말 것.

### 캡차 / 안티봇 (가장 많이 되풀이된 회귀)
- **챌린지 페이지 위에서 `evaluateJavascript` 를 한 줄도 돌리지 말 것** — 진단 목적이라도. v1.3.87 에서 이것이 무한 보안확인의 원인으로 확정됐다(관찰이 대상을 바꾼다). 챌린지 판정은 `WebView.getTitle()`(`isChallengeTitle`) 같은 Kotlin 신호만. `probeTitle` 이 그 경로.
- **챌린지 요청은 절대 가로채지 말 것.** 챌린지 호스트는 `ChallengeDetector` 격리 셋(등록 도메인 계열, 7일, 디스크 영속)에 들어가 문서·서브리소스·iframe 전부 네이티브 전담. `SniBypassClient`/`IframeScriptInjector` 는 격리 여부만 묻고 자기 예외를 만들지 않는다. 새 서비스는 `CHALLENGE_HOSTS`/`CHALLENGE_PATHS` 에 추가만. `/cdn-cgi/` 통째로 넣지 말 것(`/cdn-cgi/image/` 는 콘텐츠).
- **자식 프레임 제스처 JS(`ChildFrameGestureInjector`)는 챌린지 페이지 최상위에서도 실행된다** — `addDocumentStartJavaScript` 는 모든 프레임에 걸린다. 래퍼 첫 문장 `window.top === window` 반환 앞에 아무것도 넣지 말 것. 자식 프레임의 챌린지 판별은 `CHALLENGE_HOSTS`/`CHALLENGE_PATHS`/`CHALLENGE_TITLE`(`internal`)을 JSON 으로 옮긴 것 — JS 에 다시 타이핑하지 말 것. 격리 페이지 iframe 에 스크립트를 넣겠다고 `IframeScriptInjector` 재요청을 되살리지 말 것(TLS 지문이 달라 `cf_clearance` 가 무효가 된다, v1.3.88).
- 접속 실패(`UrlRecovery.shouldProbe` 코드)면 `clearQuarantine` — 캡차 루프보다 접속 불가가 나쁘다.
- `ChallengeCookies.resetAll` 은 챌린지 **시작 전**(`markChallengedHost(preflight=true)`) 한 곳에서만. 루프 중 `cf_clearance` 는 지우지 않는다(관찰만). 만료 문자열엔 `Secure` 필수.
- **UA 는 `UserAgentSpoof.chromeLike()` 한 곳에서만.** 허용 방향은 표식 제거(비표준 → 표준)뿐 — 접미사·데스크톱 UA 는 TLS/UA-CH 지문과 어긋나 점수가 나빠지고 과거 `ERR_CONNECTION_RESET`. UA 문자열을 바꾸면 `applyClientHints` 로 `Sec-CH-UA` 도 짝을 맞출 것.
- `EnvSpoofSwitch` 하나가 UA·Sec-CH-UA·X-Requested-With·`BrowserEnvPatch` **넷 전부**를 감싼다(A/B 가 진짜 순정 테스트여야 한다). `BrowserEnvPatch` 는 값이 이미 있으면 손대지 않고, shim 은 `Function.prototype.toString` 프록시로 `[native code]` 를 돌려준다 — 어설픈 셰이프는 부재보다 강한 신호.
- 원격 디버깅(`setWebContentsDebuggingEnabled`)은 명시적으로 `false`. `BareWebViewActivity` 에 설정을 셋 이상 넣으면 더는 순정 측정이 아니다.
- `onPermissionRequest` 는 `PROTECTED_MEDIA_ID` 만 grant(DRM), 카메라/마이크는 매니페스트 권한이 없으니 deny 유지. 위치는 즉시 거부. `javaScriptCanOpenWindowsAutomatically=false` + 광고 호스트 팝업 드롭.
- 격리 호스트에서는 `fetch` 래핑(`initBodySniff`)·브리지 노출도 꺼진다 — 그 경계를 넘기면 루프가 되살아난다.
- "이 사이트 데이터 지우고 새로고침"(`resetSite`+`forgetHost`+`clearCache`)은 사용자가 직접 부를 때만 — 자동 경로 금지(로그인 세션이 날아간다).

### SNI 우회 / DoH
- OkHttp 클라이언트는 `(fragment, followRedirects)` 2축 4개. 메인 프레임은 `followRedirects=false`(3xx 는 WebView 가 처리), 서브리소스는 `true`(WebView 는 가로챈 서브리소스 리다이렉트를 안 따라간다).
- SNI 켜짐 → 모든 https 서브리소스 가로채 단편화, 단 **cross-host + `Range` 헤더는 네이티브로**(미디어 206/스트리밍 복원력). 프라이빗 DNS 단독이면 cross-host 안 건드림.
- 메인 프레임만 `IOException` 1회 재시도(단편화는 확률적). 서브리소스는 재시도 금지(CDN 버스트가 곱해진다).
- 서브리소스 풀은 **32개/90초**(v1.3.108) — HLS 사이트가 2초 조각을 13개 CDN 호스트에 라운드로빈하면 8개 풀은 조각마다 새 TLS 핸드셰이크를 만든다(tvmon1 무한 로딩). 메인 프레임 풀(4/5초)은 키우지 말 것(RST 된 커넥션이 다음 내비게이션을 오염). 가로챈 요청에서 `If-None-Match`/`If-Modified-Since` 는 뺀다 — 304 는 `WebResourceResponse` 가 거부한다(3xx 전부). 3xx 응답은 예외가 아니라 명시적으로 `close()` + `null`(네이티브가 따라간다) — 3xx 를 `WebResourceResponse` 에 넣으려 하지 말 것.
- `DohClient`: TTL 캐시(60s~10분) + 호스트별 동시조회 합류 + 공유 클라이언트 + A 실패 시 AAAA 생략. 이 셋을 빼면 웹툰 CDN 에서 DoH 폭주로 첫 로드가 실패한다.
- 인터셉터가 심는 `Set-Cookie` 는 `CookieFlusher.schedule()` 로 디스크 flush(안 하면 프로세스 종료 시 사라진다).

### 스트림 감지 (`VideoStreamSniffer`)
- 인식 경로 셋: `detectMime`(URL — 경로 끝 확장자 → 비영숫자 경계 토큰 → 부모 폴더가 정확히 `m3u8` 인 HLS) / `observeResponseMime`(Content-Type — 우리 OkHttp 를 탄 요청만) / `observeContent`(페이지 JS 가 본 응답 앞 512B — `BodySniffSwitch`).
- **조각·부속은 절대 후보로 넣지 말 것** — `.ts`/`.m4s`/`video/mp2t`/`iso.segment`/`moof`/`styp`/`sidx`/DASH·CMAF 조각/256KB 미만 mp4. 12칸 목록에서 재생목록이 밀려난다(같은 실수를 세 번 고쳤다). `m3u8` 폴더 규칙을 mp4/webm 으로 넓히지 말 것. "마지막 조각에 점이 없으면" 판정 금지(JWT 는 점을 품는다).
- DASH 는 `media3-exoplayer-dash` 가 없어 후보로 잡지 않고 로그만.
- **추측으로 URL 패턴을 추가하지 말 것** — 관찰한 주소(로그·사용자 제공)에 근거해서만. `dumpMisses`(앞 24개 고정 + 최근) 와 요청 집계표가 무엇을 매칭해야 하는지 말해주게 되어 있다.
- 페이지에서 오는 값(`onStreamBody`·`PBInline`)은 전부 불신 — 스킴·길이·mime·페이지당 개수 재검증, 후보는 보고한 WebView 의 `pageHost` 로.
- `blob:`/MSE/DRM 은 평문 URL 이 없어 구조적으로 추출 불가 — 그런 페이지는 "스트림 못 찾음" 이 정답이다.

### 내장 플레이어 / 다운로드
- 헤더 주입(Referer/Cookie/UA)이 핵심. Referer 는 페이지 URL 이며 **이어보기 키(`resumeKey`)로도 쓰인다** — 캡처한 iframe Referer 를 `VideoPlayerActivity` 에 넘기지 말 것.
- 재생 실패 사다리 `attempt` 0(다운로드본+캐시+이어보기) → 1(**`dataSourceFactory` 자체를** 네트워크로 교체) → 2(이어보기 위치까지 버림). "다른 경로로 재시도" 를 만들 때 바꾼 것이 정말 경로인지 확인할 것(v1.3.77 은 `MediaItem` 만 바꿔 캐시를 그대로 읽었다). 실패는 반드시 `onPlayerError` 로그 + 화면 표시 뒤에만 폴백.
- 다운로드 셋: (1) **`NoOpCacheEvictor` 필수**(축출 캐시는 받은 영상을 지운다), (2) 재생 캐시는 읽기 전용(`setCacheWriteDataSinkFactory(null)` + `FLAG_IGNORE_CACHE_ON_ERROR`), (3) `ResolvingDataSource` 로 요청마다 **그 다운로드의** Referer/UA + 라이브 Cookie 재부착(HLS 는 조각 URI 만 보인다). 헤더는 다운로드마다 따로다(v1.3.115) — `OwnHeaderDownloaderFactory` 가 요청(`DownloadRequest.data` 의 페이지 주소)마다 다운로더를 만든다. **요청 호스트로 헤더를 찾는 공용 팩토리로 되돌리지 말 것** — 재생목록이 가리키는 조각 호스트는 아무도 등록한 적이 없어서 `HashMap` 의 임의 항목이 붙었고, 다른 사이트 영상을 큐에 넣는 순간 받고 있던 영상의 Referer 가 바뀔 수 있었다.
- HLS 재생은 `DownloadCenter.mediaItemFor(url)`(`streamKeys` 포함) 로 — 없으면 다운로드본과 다른 렌디션을 받아 두 번 받는다. 큐잉 직후 인덱스 공백은 `pendingRequests` 가 메운다. 재생은 `enqueue` 콜백에서 띄운다(HLS `DownloadHelper.prepare` 는 비동기).
- `getScheduler()` 는 `null`(부팅 권한 회피) — 대신 `MainActivity.onStart` 의 `resumeInterrupted` 가 큐 상태를 세어 0이면 아무것도 안 하고, 있으면 포그라운드 서비스로 재개. 일시정지 항목은 건드리지 않는다.
- 다운로드 이름 변경(v1.3.113, 목록에서 길게 누르기): 사용자가 준 이름은 `DownloadCenter` 의 SharedPreferences `titles`(다운로드 id → 이름)에 **따로** 둔다. **`DownloadRequest.data` 를 고치겠다고 같은 id 로 다시 `addDownload` 하지 말 것** — `DownloadManager.mergeRequest` 가 다 받은 다운로드를 `QUEUED` 로 되돌려 처음부터 다시 받는다. 이름은 **표시용 이름표**일 뿐이다(목록·플레이어 제목·Cast 제목) — 이어보기 키(Referer)·캐시 키·다운로드 id 로 쓰지 말 것. 입력은 `sanitizeTitle`(한 줄, 제어문자 제거, 120자)을 거치고 빈 이름은 원래 제목으로 복귀. 다운로드 id 가 URL 이라 **남은 이름은 같은 영상을 다시 받을 때 되살아난다** — `remove()` 의 `forgetTitle` 과 `rename` 의 `STATE_REMOVING` 거부를 빼지 말 것. 이름 변경 창의 포커스 요청은 `AlertDialog` **내용 슬롯 안에서**, 창이 포커스를 받은 뒤(`LocalWindowInfo.isWindowFocused`)에 — 바깥에서 하면 예외가 `runCatching` 에 삼켜져 키보드가 조용히 안 뜬다.
- **다운로드 실패 코드 (v1.3.115):** Media3 는 다운로드를 끝낸 예외를 리스너에 **한 번** 넘기고 버린다(`Download.failureReason` 은 늘 UNKNOWN). 그래서 `DownloadCenter.failureListener` 가 그 자리에서 `DownloadFailures.classify` 로 분류해 prefs 에 남기고, 목록·토스트가 `[dl:<코드> <진행>% <분>m]` + 실패한 요청의 호스트를 보여준다. **코드 읽는 법:** `http:<상태>`(401/403/410 = 거부·주소 만료, 429/5xx = 서버가 막음) / `timeout`·`socket`·`eof`·`tls` 뒤의 `:open`(응답도 못 받음)·`:read`(받는 중 끊김) / `dns` / `connect` / `disk:full`·`disk` / `parse`·`ctype`(영상이 아닌 응답) / `range` / `net:<Media3 오류 코드>` / `io:`·`err:<클래스>`. `<분>` 은 큐에 넣은(또는 ↻ 한) 뒤 지난 시간이다 — ↻ 직후 `0m` 으로 또 `http:403` 이면 주소가 죽은 것. 실패가 아닌 상태가 되면(↻·완료·삭제) 기록을 지우고, 목록은 **실패 상태일 때만** 기록을 보여준다(id 가 URL 이라 남은 기록이 같은 주소의 다음 다운로드에 붙지 않게). **코드·토스트·목록에 전체 URL 금지**(호스트만 — 쿼리에 토큰). 분류기는 예외 사슬 전체를 본다(바깥 예외는 대개 `HttpDataSourceException` 껍데기) — 분류를 고치면 `debug-tools/download-failure-check/run.sh` 를 다시 돌릴 것.
- **다운로드 인내·락 (v1.3.115):** `MIN_RETRY_COUNT = 30` — Media3 기본 5 는 **새 바이트 없이 연속 6번 실패(기다림 0~4초, 합쳐 약 10초)** 면 포기라, 신호가 잠깐 약해지거나 망이 바뀌는 순간을 못 넘긴다. 30 은 즉시 실패 기준 2분 남짓(요청이 타임아웃까지 가면 10분쯤) — 그동안 목록에는 "받는 중" 으로 보이고 동시 슬롯 2개 중 하나를 쓴다(주소가 죽은 영상도 마찬가지). 받는 동안 `VideoDownloadService` 가 웨이크락(10분 타임아웃, 1초 알림 틱에서 60초마다 재무장)과 Wi-Fi 락을 잡고, 받는 것이 없어지면(틱·`onIdle`·`onDestroy`) 놓는다 — 포그라운드 서비스는 프로세스만 살릴 뿐 CPU 는 재운다. 실효가 있는 쪽은 웨이크락이다: Wi-Fi 락(`WIFI_MODE_FULL_HIGH_PERF`)은 API 34 부터 `LOW_LATENCY` 로 대체되어 **화면이 켜져 있고 앱이 앞에 있을 때만** 동작한다(공식 문서) — "화면이 꺼져도 Wi-Fi 유지" 라고 믿지 말 것. 타임아웃 없는 `acquire()` 로 바꾸지 말 것. `onIdle` 해제를 빼지 말 것(네트워크 대기 중에는 틱이 멈춰 Wi-Fi 락이 대기 내내 잡힌다).
- **다운로드 실패 — 미확정:** 사용자 기기에서 "받다가 실패" 한 원인은 v1.3.115 시점에 **확인되지 않았다.** 위 보강(인내·락·다운로드별 헤더)은 코드에서 찾은 약점이지 확인된 원인이 아니다 — 다음 보고의 `[dl:…]` 코드가 가른다. `http:403`/`410` 이 반복되면 다음 판은 "주소 갱신 후 이어받기" 다: HLS 는 재생목록이 다운로드 캐시에 남아 **조각 주소가 처음 받은 때 것으로 고정**되고(토큰이 만료되면 ↻ 가 영영 실패), 단일 파일은 새 주소의 캐시 키가 달라 처음부터 다시 받게 된다.
- `DefaultLoadControl` min 30s / max 120s — `minBufferMs >= bufferForPlaybackAfterRebufferMs`, `maxBufferMs >= minBufferMs` 어기면 빌더가 던진다.
- **내장 플레이어 제스처 (`PlayerGestureView`, v1.3.116):** 제스처 세트는 WebView 풀스크린과 같다(탭 토글, 더블탭 ±10초·가운데 재생/정지, 옆으로 밀어 ±10초 한 스텝, 세로 밝기/볼륨, 핀치 줌) — 영상 전환만 없다. 피드백은 같은 `FullscreenGestureHud`. **잡지 말 것:**
  - 터치 레이어는 `playerView.overlayFrameLayout` 에 둔다 — Media3 가 그 프레임을 **컨트롤러 아래**에 깔기 때문에 z-order 가 곧 히트 테스트다(버튼·스크러버에 떨어진 터치는 컨트롤러가 먹고, 나머지만 온다). 루트에서 `dispatchTouchEvent` 로 전부 가로채는 방식으로 바꾸면 스크러버 드래그와 옆 밀기를 직접 갈라야 한다.
  - **컨트롤러는 빈 곳 터치를 먹지 않는다**(배경은 클릭 불가 View, `PlayerControlView` 에 `onTouchEvent` 없음 — Media3 1.4.1 소스로 확인). 컨트롤이 떠 있을 때의 빈 곳 탭도 우리 뷰로 온다 → 탭은 `isControllerFullyVisible` 로 **보이기/숨기기 둘 다** 해야 한다. `showController()` 만 부르면 두 번째 탭이 타임아웃만 다시 건다(v1.3.115 까지의 버그 — "다시 터치해도 컨트롤이 안 사라진다").
  - `playerView.isMotionEventSplittingEnabled = false` 를 빼지 말 것 — 빼면 컨트롤이 떠 있을 때 두 번째 손가락이 버튼 위에 떨어지면 그 버튼의 별도 터치로 쪼개져, 핀치가 ⏯ 를 누른다.
  - 드래그·두 번째 손가락이 제스처를 가져가면 `cancelTaps` 로 `GestureDetector` 에 CANCEL 을 한 번 보내고 그 제스처 동안 더 먹이지 않는다(안 하면 드래그 끝의 UP 이 탭·롱프레스로도 보고된다). 더블탭·스와이프 스텝이 난 제스처는 `spent` 로 나머지 움직임을 버린다.
  - 줌 대상은 SurfaceView 가 아니라 **그 부모(Media3 의 aspect-ratio 프레임)** — SurfaceView 만 키우면 프레임 경계에서 잘려 검은 띠로 못 넓어진다. `FullscreenZoom` 의 초점 좌표는 대상의 부모(PlayerView) 좌표계다(`feedZoom` 의 오프셋). 그 프레임은 화면보다 작으므로(레터박스) `FullscreenZoom` 에 **`viewport = { playerView }` 를 넘긴다** — 빼면 이동 한계가 "대상 = 화면" 을 전제해, 확대했을 때 한쪽은 잘리고 반대쪽엔 검은 띠가 남는다. WebView 풀스크린은 `viewport` 를 안 넘긴다(대상이 화면 전체라 띠가 0, 계산이 종전과 같다).
  - **확대는 한 손가락 제스처를 빼앗지 않는다** — 확대 중에도 한 손가락은 옆 밀기·밝기·볼륨·더블탭 ±10초 그대로, 화면 이동은 두 손가락(MX Player 방식). WebView 풀스크린(확대 중 한 손가락 = 팬, 더블탭 = 원래 크기)과 **의도적으로 다르다**: 여기서는 화면을 채워 놓고 영화 한 편을 통째로 보므로, 그 규칙을 옮기면 "확대하면 제스처가 죽는다" 가 된다. 리셋은 핀치로 줄이기(`settle`). 한 손가락 팬을 되살리지 말 것.
  - `GestureDetector` 의 롱프레스는 꺼 둔다(`setIsLongpressEnabled(false)`) — 켜면 조금 길게 누른 탭이 `onSingleTapConfirmed` 없이 버려져 "다시 눌러도 컨트롤이 안 사라진다" 가 다른 경로로 되살아난다.
  - 스크러버는 타입(`DefaultTimeBar`)으로 찾는다 — Media3 의 리소스 id 는 자기 `R` 클래스에 있어 로컬 타입 검사에서 풀리지 않는다.
  - **미확정:** 사용자는 v1.3.115 에서 "더블탭 ±10초만 되고 다른 제스처는 안 된다" 고 했다. 옆으로 밀기·핀치 줌은 없던 기능이라 설명되지만, 세로 밝기/볼륨은 옛 코드로도 동작했어야 하는데 죽을 이유를 코드에서 찾지 못했다 — v1.3.116 에서도 세로 드래그에 HUD 가 안 뜬다고 하면 터치가 우리 뷰에 MOVE 로 오지 않는 것이다(그때는 터치 레이어를 루트로 올리는 쪽을 볼 것).

### 인라인 플레이어 (사이트 영상 자리 교체)
- 자동 요청은 후보가 없으면 버리지 않고 대기(`streamRevision` 갱신 시 재시도), `createdAt` 30초 마감. 같은 영상 재보고는 원래 `createdAt` 유지. 수동(`manual`)은 `armManual` 3초 창 안에서만 수동으로 친다(창 밖 `manual=true` 는 페이지가 지어낸 값).
- 세션 중 **다른 영상 자동 보고는 대체하지 않고 `deferred` 보류 → `hidden`/`gone`/`notrack` 종료 시 승격**(2초 이내 것만). `endUnusable`/`reportGone` 에서 `deferred` 는 **`end()` 전에** 붙잡을 것. `start()` 는 비운다.
- `NO_TRACK_MS`(1.5초) 타이머는 `reportRect` 가 `isUsable` 검사 **전에** 지운다 — 뒤로 옮기면 정상 세션이 `[notrack]` 으로 끝난다.
- 401/403/410 + `attempt==0` + `!reachedReady` 면 헤더(Referer/Origin) 빼고 `replaceSession` 1회 — `start()` 로 바꾸면 타이머가 재무장되고 보류분이 비워진다. `!reachedReady` 를 빼면 재생 중 토큰 만료가 처음부터 다시 재생된다. 캡처한 Referer/Origin 은 짝 그대로(Referer null 이어도 페이지 주소로 채우지 않는다).
- `onError` 가드는 동등성(`!=`) — `remember(session)` 이 data class 동등성으로 재사용하므로 동일성 비교는 모든 에러를 삼킨다.
- 실패 스트림은 `noteFailed` 로 기억해 자동 재교체 루프를 막는다(수동은 막지 않음).
- rect 는 값이 아니라 람다로 넘기고 `Modifier.layout {}` 안에서만 읽는다(값으로 넘기면 스크롤마다 BrowserScreen 전체 recompose). 서피스는 XML TextureView.
- JS `relayed` 맵은 `Object.create(null)`, id 는 `/^[A-Za-z0-9_-]{1,64}$/`, `gone` 은 보고한 프레임(`contentWindow === ev.source`)만, `__pbInlineCmd` 는 자식이 `ev.source === window.parent` 일 때만.
- 자동 모드의 교체 **시도** 실패는 토스트 없음(모든 영상 페이지에 뜬다); 이미 뜬 오버레이가 사라지는 건 자동이어도 코드 토스트.

### Chromecast
- **보내는 방식은 둘: 폰 중계(기본, v1.3.112) → 안 되면 원본 주소 직접 전송(폴백).** 탭 미러링은 불가. 폰 중계 = `cast/relay` 의 LAN HTTP 서버가 TV 요청을 받아 **다운로드 캐시(읽기 전용) → 없는 부분만 Referer/Origin/UA + 라이브 Cookie 를 붙여 업스트림**. 직접 전송은 TV 가 자기 회선으로 받아가 헤더가 하나도 안 실린다. **폴백을 지우지 말 것** — "지금보다 나빠지지 않는다" 의 근거다.
- **Cast 가 연결돼 있으면 "재생" 은 TV 로**(`playCandidate` 의 `isConnected` 분기 = ▶ FAB·⋮ 플레이어로 재생·롱프레스 재생·받으면서 바로 보기, 그리고 다운로드 목록 ▶). 폰에서 보려면 연결을 끊는다. `VideoPlayerActivity.start` 를 직접 부르는 곳(인라인 오버레이의 전체화면)은 폰 그대로.
- **스트림이 잡히는 즉시 자동으로 보내지 말 것.** 자동 전송은 "연결하는 순간 이미 잡혀 있던 스트림" 하나뿐(`CastSessionBridge.onConnected` — 브라우저 화면이 composition 에 있는 동안만 설치, 다른 화면에서 연결하면 안내 토스트만). `onSessionResumed` 에서는 아무것도 로드하지 않는다(재개된 세션에 다시 보내면 보고 있던 영상을 덮는다). 거기서 하는 일은 `rewatch` 뿐이다(v1.3.114) — 다시 연결될 때마다 `RemoteMediaClient` 가 새로 생겨 실패 콜백·프로그레스 리스너가 사라지므로 다시 건다. 브리지 리스너는 `onPause` 에서 풀리므로 `CastRelayService` 의 리스너도 `rewatch` 를 부른다.
- 로드 결과는 번호(`loadSeq`)로 추적, 로드당 토스트 1회, `REPLACED` 는 로그만.
- 리시버가 로드를 받아들이기(`acceptedSeq`) 전의 `onMediaError`·IDLE/ERROR 는 토스트하지 말 것 — 이전 미디어 몫일 수 있고(빠른 두 번째 전송의 `LOAD_INTERRUPTED 904`), 새 로드 탓으로 돌리면 그 로드의 진짜 실패 토스트까지 막힌다. 수락 전 실패는 결과 콜백의 `[cast:load:<status>:<detailed>]` 가 보고한다. `904`(LOAD_INTERRUPTED)·`LOAD_CANCELLED` 는 수락 **뒤**에도 무시한다(v1.3.114 — 리시버가 일찍 수락하므로 직전 로드의 끊김이 수락 뒤에 올 수 있다).
- **"수락" 은 "받아갔다" 가 아니다 (v1.3.114).** 리시버는 영상을 한 바이트도 받기 전에 로드를 수락한다(실기기: 수락 → `[cast:idle:error] [relay req=0 err=0]`). 그래서 **TV 가 폰에 접속하지 못하는 경우는 거부(`[relay:load:…]`)가 아니라 수락 뒤 IDLE/ERROR 로 나온다.** 수락 뒤 실패인데 그 중계 세션의 유효 요청이 0건(`CastRelay.requests(token) == 0`)이면 `resendDirectIfUnreached` 가 **2초 뒤 다시 확인**해서(여전히 0건 + IDLE/ERROR) `[relay:unreached:<idle|코드> req=0 err=0 conn=N]` 토스트 후 원본 주소로 직접 전송한다. **2초 확인을 빼지 말 것** — 수락 직후의 에러는 직전 미디어 몫일 수 있고, 즉시 폴백하면 멀쩡히 시작 중인 중계 로드를 직접 전송으로 덮는다. 에러는 왔는데 TV 가 아직 로딩 중이라 하고 요청이 0건이면 2초 간격으로 최대 5번(약 10초) 더 본 뒤 전송한다(그냥 빠지면 토스트가 영영 안 뜬다). 대기 중에 세션이 끊기거나 `remoteMediaClient` 가 바뀌었으면 그만둔다. 요청이 한 건이라도 있었으면(`req>0`) 폴백하지 않는다(재생되던 영상을 처음 받는 것처럼 다시 시작시키지 않는다). 직접 전송까지 실패하면 토스트 끝에 "Cast 연결을 끊었다 다시 연결" 안내(`relayFailed`) — 직접 로드는 다시 폴백하지 않는다.
- **중계 코드 읽는 법:** 준비 실패 `[relay:noip]`(Wi-Fi/이더넷 IPv4 없음) / `[relay:bind]` / `[relay:src:<http>]`·`[relay:src:io]`(폰도 그 주소를 못 받음) → 직접 전송. TV 가 중계 로드를 거부 `[relay:load:<status>:<detailed> req=N err=C conn=M]` → 직접 전송(`seq == loadSeq` 일 때만, 직접 로드는 다시 폴백하지 않는다). `req` = 그 세션의 유효 요청 수, `conn` = 세션을 연 뒤 폰 포트에 도달한 접속 수(v1.3.114). `req=0 conn=0` = TV 가 폰까지 오지도 못함(공유기의 기기 간 격리, 리시버 상태 등), `req=0 conn>0` = 왔는데 거절됨(서명·경로 불일치, 사전 요청만 하고 끝남), `err=403` = 폰이 업스트림에서 거부당함, `err=-1` I/O / `-2` 재생목록 4MiB 초과 / `-3` 길이 모르는 중간 범위. 수락 **뒤** 실패는 `req=0` 이면 위의 `[relay:unreached]` 폴백, 아니면 폴백 없이 `[cast:error:…] [relay req=N err=C conn=M]`(중계 서버가 이미 내려갔으면 `[relay stopped]`).
- **중계 서버 — 잡지 말 것:**
  - 중계 주소는 **서명된 것만** 받는다(`/r/<token>/<b64url(url)>.<b64url(HMAC-SHA256(secret, "<token>\n<url>") 앞 16바이트)>/<name>`). 서명·토큰 확인을 빼면 같은 Wi-Fi 의 누구나 폰을 쿠키 달린 오픈 프록시로 쓴다. 와일드카드가 아니라 **Wi-Fi 주소에만** 바인드.
  - 재생목록의 상대 주소 해석은 Media3 **`UriUtil.resolve`**, 기준 주소는 리다이렉트 뒤 주소(`DataSource.getUri()`) — 다운로드 캐시 키가 그 문자열이라 `java.net.URI` 등으로 바꾸면 받아 둔 조각이 캐시에 안 맞는다.
  - 업스트림은 `DownloadCenter.playbackDataSourceFactory`(읽기 전용) — 캐시에 쓰는 데이터 소스 금지(축출기가 없다).
  - **변형 필터 순번은 Media3 `HlsPlaylistParser` 와 같아야 한다:** `#EXT-X-STREAM-INF` 와 `#EXT-X-I-FRAME-STREAM-INF` 가 **한 목록**(파일 순서, URL 중복 제거), 오디오는 `URI` 가 있는 `TYPE=AUDIO` 만. 어긋나면 TV 가 받아 두지 않은 화질을 고른다(받아 둔 파일이 안 쓰인다). 남는 일반 변형이 0이면 필터 무효. 필터는 세션의 입구 주소에만.
  - 로그·토스트·알림에 **전체 URL 금지**(쿼리에 토큰) — 호스트만. 조각 요청마다 로그·`UsageStats.hit` 금지.
  - `RelayHttp`/`HlsRelayRewriter`/`RelayServer` 는 **순수 JVM 유지**(android/androidx/프로젝트 import 금지) — 그래야 `debug-tools/relay-harness` 로 로컬 검증이 된다.
  - 재생목록은 `position == 0` 이면 Range 가 있어도 전체를 200 으로(닫힌 Range 면 업스트림을 `(0, -1)` 로 다시 연다 — 치환에 전체 본문이 필요하다). 내용 스니핑(`sniffContentType`)은 `position == 0` 에서만, 못 알아본 HLS 조각은 `video/mp2t`(암호화 조각은 내용으로 못 가린다).
- `CastRelay.prepare`: 서버는 사전 확인(헤더 사다리) **뒤에** `serverLock` 안에서 잡는다 — 사전 확인 중 다른 전송의 `stop()` 이 오면 죽은 서버(포트 0)에 세션을 연다. 헤더 사다리는 **401/403/410 에서만** 다음 세트로(브라우저: 캡처한 Referer/Origin 짝 → 페이지 주소 → 없음, 다운로드 목록: 받을 때의 Referer → 없음). **전송마다 새 서버(새 포트)** 를 띄운다(`freshServerOn`, v1.3.114) — 새 전송은 TV 의 이전 재생을 대체하므로 이전 세션은 쓸모가 없고, 재연결이 폰 쪽에서 하는 일(서버 재시작)을 매 전송이 하게 된다. `[relay:unreached]` 의 원인이 확정되기 전에는 서버 재사용으로 되돌리지 말 것. 새 서버의 `lastRequestAt` 은 **현재 시각으로 시작**한다 — 0이면 `CastRelayService` 감시 틱이 방금 띄운 중계를 "서비스 시작 이후 계속 유휴" 로 보고 끈다(한 편을 5분 넘게 본 뒤 다음 편을 보낼 때).
- **TV 이어보기 (v1.3.114):** `CastSource.resumeKey` = 페이지 주소 — 폰 플레이어의 `resumeKey`·사이트 플레이어와 같은 `WatchProgressStore` 키(다운로드 목록은 받을 때의 페이지 주소). 로드에 `setCurrentTime` 으로 시작 위치를 싣고, `RemoteMediaClient` 프로그레스 리스너(10초)가 **PLAYING 중에만** 같은 키에 저장, IDLE/FINISHED 면 삭제. **10초 미만 위치로는 `save` 를 부르지 말 것** — `WatchProgressStore.save` 는 10초 미만이면 항목을 지우는데, 리시버는 시작 위치로 뛰기 전에 잠깐 0을 보고한다(이어볼 위치가 지워진다). 저장은 `acceptedSeq == loadSeq` 이고 `contentId` 가 우리가 보낸 주소일 때만(다른 송신기가 올린 영상의 위치를 우리 키에 쓰지 않게), 삭제는 `contentId` 가 **정확히 일치**할 때만(끝 20초는 `save` 가 이미 지우므로 엄격해도 잃는 것이 없다). `ResumeSwitch` 를 따른다. 다운로드 이름표는 키가 아니다. **`ResumeBridge.save` 의 "같은 페이지가 직전과 같은 위치를 다시 보고하면 무시" 를 빼지 말 것** — 정지된 페이지 영상은 페이지가 숨겨지거나 떠날 때 옛 위치를 다시 저장하므로, TV(나 폰 플레이어)가 옮겨 놓은 위치가 페이지를 떠나는 순간 되돌아간다.
- `CastRelayService`: `onStartCommand` 는 어떤 액션이든 `startForeground` 먼저. `stop()` 이 `startForegroundService` 와 `startForeground` 사이에 오면 `stopRequested` 로 미룬다(그 사이의 `stopService` 는 앱을 죽인다). "중계 중지" 는 **`CastSessionBridge.abandonLoad()` 를 먼저** — 안 하면 취소된 로드의 실패 콜백이 원본 주소로 다시 보낸다. 세션 종료 감지는 서비스 자신의 리스너가 맡는다(bridge 리스너는 `onPause` 에서 해제된다).
- 한계: 스니퍼가 못 잡는 사이트·`blob:`/DRM 은 그대로 불가. 중계는 SNI 우회·프라이빗 DNS 를 타지 않는다(다운로더와 같은 `DefaultHttpDataSource`). `MediaInfo.setHlsVideoSegmentFormat` 류 힌트는 넣지 않았다 — `[cast:error:1xx/4xx/5xx]` 가 보고되면 다음 판. 수락 뒤 실패의 자동 폴백은 `req=0` 일 때뿐이다. TV 재생 위치는 10초 단위로, 폰 앱이 살아 있는 동안만 저장된다(앱이 죽었다 살아나면 다음 전송 전까지 저장 안 됨). 폰 페이지의 영상을 계속 재생해 두면 같은 키를 TV 와 번갈아 덮어쓴다. `[relay req=0]` 의 원인(폰 중계 서버 상태인지 TV 리시버 상태인지)은 **미확정** — 다음 보고의 `conn=` 값이 가른다(`conn=0` 이 재연결 전까지 반복되면 TV·네트워크 쪽, 새 서버로 바로 풀리면 폰 쪽이었던 것).

### 풀스크린 (`GestureCapturingFrame`)
- raw 터치는 **사이트로 포워드**(`super.dispatchTouchEvent`) — 앱은 사이트가 안 주는 제스처만 얹는다(세로 밝기/볼륨, 2손가락 전환, 1손가락 스와이프 ±10초, 핀치 줌). 엔게이지 순간 자식에 `ACTION_CANCEL`. (v1.3.39~41 의 "raw 터치 완전 소비" 는 iframe 플레이어에서 터치가 먹통이 되어 폐기됨 — 되살리지 말 것.)
- HUD 는 네이티브 `FullscreenGestureHud` — DOM 오버레이는 네이티브 풀스크린에서 안 그려진다. CustomView 는 `addView(view, 0, …)` **인덱스 0**(HUD 가 위, 줌 대상 `getChildAt(0)`).
- 스와이프 시킹은 하단 20%(`SEEK_BAND_MAX_Y_RATIO`) 제외 — 1.0 으로 올리면 사이트 스크러버가 오발화.
- 가장자리 시작(`fromEdge`) 판정은 `ACTION_DOWN` 에서만, 하한(위/아래 48dp, 좌/우 24dp) 0 으로 내리지 말 것. 판정 자체는 `SystemEdgeGuard` 한 곳에 있고 내장 플레이어(`PlayerGestureView`)도 같은 것을 쓴다(v1.3.116) — 한쪽만 고치려고 다시 복사하지 말 것.
- 컷아웃 `SHORT_EDGES` 는 풀스크린 동안만(밖에서 두면 주소창이 카메라 구멍 밑으로).
- 영상 크기: **잘림 없는 최대**(contain)가 기본 — `object-fit:cover`/자동 확대 금지(사용자가 명시 거절). `initFullscreenFit` 은 속성 선택자 스타일시트(인라인이면 사이트 리사이즈 핸들러와 싸운다), 점수 0.97 이상이면 손대지 않음.
- 핀치 줌은 View 변환(JS/CSS 아님). 1배 판정에서 "벌어짐 > 이동" 조건을 빼면 2손가락 전환이 줌으로 남는다.
- 회전은 `DETECT_VIDEO_ORIENTATION_JS` + 200ms×8 재프로브(intrinsic 크기 미확정 대비).

### 제스처 JS (`video_gestures.js`, 비풀스크린)
- 싱글탭은 앱이 가로채지 않고 사이트로(컨트롤 레이어). 재생/정지는 중앙 더블탭 → `playPauseAtPoint`(오버레이 요소면 합성 클릭, `looksInteractive` 면 사이트에 맡김). 좌/우 더블탭 ∓/±10초는 **영상 박스 기준**(`rel<0.35`/`>0.65`).
- 작은 인터랙티브 컨트롤(면적 < 영상 절반) 위 탭은 통과. 탭이 아닌 제스처 끝엔 `suppressClick`.
- 롱프레스 취소 리스너는 **`window` 캡처**(document 의 `stopImmediatePropagation` 에 막히지 않게). 롱프레스는 이동 12px 에 취소.
- cross-origin iframe 은 `postMessage` 릴레이(`__pbFs`/`__pbOpenVideo`/`__pbStreamBody`/`__pbPressedAway`/`__pbResume`) — 직계 자식 프레임 메시지만 받고 모양을 거른다.
- 자식 프레임 주입 경로는 둘: 비격리 페이지는 `IframeScriptInjector`(HTML 재요청, `</body>` 앞), 모든 페이지는 `ChildFrameGestureInjector`(document-start, `DOMContentLoaded`). 겹치면 `__pbGestureInstalled` 로 뒤의 것이 no-op. document-start 경로로 실린 프레임은 브리지와 무관하게 `__pbBodySniffOff=true` — 브리지 `bodySniffEnabled()` 는 최상위 호스트만 보므로 격리 호스트 iframe 에서도 fetch 를 감싸게 된다. 래퍼에서 브리지 판단으로 다시 켜지 말 것.
- 이어보기(`initResume`)는 브리지가 없는 프레임이면 부모로 `__pbResume` 릴레이(save/load/clear), 부모는 직계 자식 메시지만 받고 `load` 답(`__pbResumePos`)은 `window.parent` 에서 온 것만 받는다(v1.3.106). 브리지 없이 빠지게 되돌리지 말 것(iframe 플레이어의 이어보기가 죽는다). 늦은 답은 `currentTime > 10초` 면 적용하지 않는다 — 이 가드를 빼면 보고 있던 영상이 뒤로 튄다.
- 멈춤 감시(`initStallWatch`, v1.3.107): 재생 중 8초 무진행이면 탐색으로 풀고 `[stall:net|buf #n]` 토스트, 3회 뒤 `[stall:giveup]`. 정지·페이지가 시작한 탐색·길이 미확정·끝 2초 전은 건드리지 않는다. **잡지 말 것:** `eligible()` 에 `!seeking` 을 다시 넣지 말 것(우리 점프 뒤 MSE 가 `seeking` 을 유지해 2회차·포기가 죽는다); 요소의 `__pbStallLease` 를 빼지 말 것(같은 출처 프레임 둘이 한 영상을 영원히 밀어 보낸다); `runFsGesture` seek/switch 의 `quiet` 를 빼지 말 것(풀스크린 HUD 와 DOM 토스트가 겹친다). `net` 이 반복 보고되면 다음 판은 격리 페이지의 미디어 요청 광고 차단 면제(v1.3.88 사다리 2/3).
- 풀스크린에선 `window.__pb.fsActive` 로 in-document 경로가 빠진다. Kotlin 은 이 플래그를 최상위에만 넣으므로 자식 프레임은 자기 문서가 풀스크린이면(`docInFullscreen()`) `tapOnly` — 탭·더블탭만 우리 것, 드래그·2손가락은 Kotlin·사이트 몫이고 그 touchend 도 삼키지 않는다(v1.3.105 — 비례 스크럽과 Kotlin ±10초가 겹쳐 수 분씩 튀었다). 통째로 비키게 바꾸면 iframe 플레이어의 풀스크린 더블탭 ±10초가 사라진다.

### 방문 링크 표시 (프라이버시가 설계 중심)
- 기록 URL 은 절대 페이지로 안 넘긴다 — **64비트 해시만**, `'use strict'` 클로저 안 `{ __proto__: null }` 리터럴. `window` 에 올리지 말 것.
- **해시를 페이지가 패치할 수 있는 내장 함수(`Array.isArray`/`Object.create`/`push`/`Set`/`JSON.stringify` …)에 넘기지 말 것** — 리터럴 문법과 인덱스 대입만.
- `VisitedLinkKeys.kt` ↔ `visited_links.js` 의 `siteKey`/`keyOf`/`hash` 는 **비트 단위로 같아야** 한다(어긋나면 조용히 죽는다). 사이트 키 = 호스트 마지막 숫자 묶음 → `#`, 숫자 라벨에 글자 없으면 null(`163.com`).
- 두 번째 인자 기대 사이트 키가 `location.hostname` 과 다르면 즉시 빠진다(탭 전환 중 `getUrl()` 이 앞서 간다). 재주입 세대 구분은 `window.__pbVisited` 객체 정체성.
- 토글 꺼지면 `flatMapLatest` 로 구독 자체를 끊는다.
- 방문 표시 지우기(링크 롱프레스 메뉴, v1.3.109): 표시는 **기록 해시 집합 + JS `clicked` 목록** 둘에서 온다 — 지울 땐 둘 다 뺀다. `forgetVisited` 는 페이지 키가 같은 기록 행 전부(미러 숫자·스킴·끝 슬래시 무관) 삭제, `VisitedLinkMarker.forget` 은 인덱스에서 즉시 빼고 `rebuild` 가 되살리지 못하게 보류하며(보류는 스냅샷에 그 글이 없어지면 즉시 끝, 5초는 상한 — 시간만 보는 보류로 되돌리지 말 것: 지운 직후 다시 연 글이 표시되지 않는다; `forgotten` 은 `forgetLock` 아래에서만 고쳐 쓴다), `apply(…, forget = hash)` 는 페이로드가 없어도 `[]` 로 주입한다(안 하면 옛 클로저가 표시를 들고 있다). 스크립트의 `forget` 해시는 `prev.clicked` 에서 넘겨받지 않는다. 메뉴 항목은 `canForget`(숫자 도메인)일 때만 — Chromium `:visited` 는 링크 단위로 못 지운다. `apply` 의 `isChallengeTitle` 게이트를 빼지 말 것(메뉴에서 직접 부르는 경로).

### 웹툰 이미지 정렬 / 요소 숨기기 / 링크 롱프레스
- 이미지 정렬: 10~20자리 순수 숫자 파일명만, **`cloneNode` 금지**(lazyload 끊김), 기본값을 "모든 사이트" 로 바꾸지 말 것, 사이트별 기억 키는 `VisitedLinkKeys.siteKey`.
- 요소 숨기기: 적용은 CSS(`adoptedStyleSheets` → `<style>` 폴백 유지), `insertRule` 개별 try/catch, `html`/`body` 매칭 건너뜀. `validSelector` 를 풀지 말 것 — 특히 `,`(`a, html` 이 통과). 새 문서 로드 중(`loading`)엔 `EXIT` JS 를 보내지 말 것(챌린지일 수 있다). 피커·`apply` 는 `pickBlockedReason` 게이트 뒤에서만.
- 링크 롱프레스 좌표: 터치 리스너는 `false` 반환(true 면 페이지 터치가 죽는다), `wv.scale` 나눗셈 유지. `startAt` 은 `linkAt`(링크 그대로) → 없을 때만 `tapAt`(48px 확대) — 되돌리지 말 것. 피커 안 롱프레스 결과에 `grow` 넣지 말 것, `onUp` 의 `if (d.held) return` 유지, `render()` 의 `flashT` 가드 유지, `exit()` 의 타이머 정리 유지.

### 멀티탭
- 탭 전환은 WebView 객체 swap. 닫히면 `destroy()`. 슬라이드 애니메이션은 스와이프만 arm(닫힌 탭을 슬라이드하면 파괴된 WebView 참조).
- `TabWebStateStore` restore 는 try/catch + 손상 블롭 삭제 + URL 로드 폴백, >1.5MB 는 저장 스킵.
- 드래그는 자체 포인터 구현(플랫폼 DnD 는 실기기에서 드롭 실패). `tabDragSource` 는 `combinedClickable` **뒤에** 체이닝. 이동·릴리스는 컨테이너(`tabDragContainer`, Initial 패스 소비)가 소유 — 카드는 lazy 라 자동 스크롤로 dispose 된다.
- 그룹 삭제 시 탭은 살아남고 `groupId` 만 null(사용자 실수 보호 — 바꾸지 말 것). `closeTabs` 의 orphan sanitization(부모 닫힌 자식 `parentTabId` null) 필수. `TabPersistence` 스키마 추가는 `optString().ifBlank { null }` 로 하위 호환.
- 링크 새 탭 토글 게이트: `isForMainFrame && hasGesture && !isRedirect && method=="GET"` + http/https. `GET` 조건을 빼면 챌린지 통과 직후 POST 가 새 탭 GET 으로 열려 캡차가 처음부터.
- 백그라운드 탭은 `TabTitlePrefetcher` 로 제목만 채우고 활성화하지 않는다.
- 탭 복제(`duplicateTab`, v1.3.110): 히스토리는 새 id 의 `TabWebStateStore` 블롭으로 넘긴다 — 원본에 라이브 WebView 가 있으면 `save(newId, 원본 WebView)`, 없으면 `copy`. `seedState` 는 탭을 **게시하기 전에** 돈다(새 WebView 의 첫 빌드 `restore` 가 블롭을 찾아야 한다 — 뒤로 옮기지 말 것). `_pendingLoadUrl` 을 세우지 말 것(복원 위에 로드가 한 번 더 얹힌다). 복제본은 `parentTabId=null` — 자식으로 만들면 뒤로가기 소진 시 `tryReturnToParent` 가 복제본을 닫는다. 원본 바로 뒤 + 같은 그룹.

### 기능 사용 기록 (`UsageStats`, v1.3.111)
- 목적은 **안 쓰는 기능을 숫자로 골라 지우는 것**. 설정 → "기능 사용 기록" 에서 보고 "전체 복사" 로 받는다. 기기 안에만, **기능 이름·횟수·마지막 사용 시각만** — URL·제목·호스트를 값으로든 키로든 넣지 말 것.
- `UsageFeature` enum **이름이 저장 키**다 — 이름을 바꾸면 그 기능의 횟수가 0부터 다시 시작한다. 라벨(한글)은 바꿔도 된다. 기능을 지울 땐 enum 항목과 `hit` 호출을 같이 지운다(남은 키는 다시 읽히지 않는다).
- **새 기능(메뉴 항목·제스처·자동 동작)을 만들면 `UsageFeature` 항목 + `UsageStats.hit` 한 줄을 같이 넣을 것** — 목록에 없는 기능은 "안 씀" 으로도 안 보인다.
- `hit` 은 호출마다 SharedPreferences `apply()` 다 — `shouldInterceptRequest`·터치 MOVE 같은 요청당/프레임당 경로에 넣지 말 것(제스처는 엔게이지 시 1회). 페이지 JS 가 마음대로 부를 수 있는 브리지 메서드에서는 페이지당 1회로 묶는다(`ResumeBridge.countedUrl`).
- 세는 곳은 전부 Kotlin 이다 — 횟수를 세겠다고 JS 자산·브리지·`evaluateJavascript` 를 늘리지 말 것(페이지 안 제스처·쿠키 배너·광고 차단·멈춤 감시를 안 세는 이유). 버튼이 없는 기능(방문 표시·숨긴 요소)은 `injectPageScripts` 의 `notePassiveFeatureUse` 가 "할 일이 있던 페이지 로드" 로 센다.
- 메뉴(링크·영상 롱프레스)의 `features` 리스트는 바로 위 항목 배열과 **같은 순서** — 항목을 넣거나 빼면 둘 다 고친다.

### URL 숫자 복구 / 기타
- 자동 복구는 접속 실패 코드(`-1/-2/-6/-7/-8/-11/-16`)만, HTTP 404/5xx 는 대상 아님. 도메인 숫자 → 경로 → 쿼리 순. 60s 후보 제외 + 2분 5회 예산. 수동(`findAlternative`)은 예산 가드 없음.
- 업데이트: GitHub API 403/429 → `releases/latest` 리다이렉트 `Location` 에서 태그 추출 폴백. 자동 확인은 6시간 1회. 설치는 `PackageInstaller` 세션(실패 시 인텐트 폴백).
- 이어보기: `WatchProgressStore`(SharedPreferences) — Room 테이블 추가 금지(`fallbackToDestructiveMigration` 이 즐겨찾기/기록을 날린다). 새 영속 데이터도 같은 패턴.
- 쿠키 배너 셀렉터 추가는 try/catch 패턴 유지(와일드카드 셀렉터가 throw).

## 종속성

Compose BOM `2024.06.00` · Room `2.6.1`(KSP) · appcompat `1.7.0` · mediarouter `1.7.0` + play-services-cast-framework `21.5.0` · webkit `1.11.0` · media3 `1.4.1`(exoplayer/hls/ui — dash 없음) · OkHttp `4.12.0` · DataStore `1.1.1`

## 작업 시 주의사항

- **버전 bump:** 기능 추가/수정 commit 과 함께 `versionCode`/`versionName` 증가(자체 업데이트 필수). 태그 `v1.3.x` push 가 릴리스.
- **commit:** `feat(scope):` / `fix(scope):`. scope 는 `ui`, `player`, `sni`, `adblock`, `cookies`, `cast`, `tabs`, `debug` 등.
- **문서 동기화:** 기능 추가/제거 시 `README.md` "주요 기능" + 이 문서의 디렉터리 구조/규칙을 같은 commit 에. 조사 서사가 길어지면 `docs/HISTORY.md` 에 쓰고 여기엔 규칙만.
- **JS 자산:** WebView 컨텍스트 실행 — `console.log` 남기지 말 것.
- **광고 차단:** 새 도메인은 `AdBlocker.BLOCKED_HOSTS` 에 host suffix(endsWith 매칭).
- **SNI:** KT/SKT DPI 정책이 자주 바뀌어 fragmentation 파라미터 조정이 필요할 수 있음. `DebugLog` 로 진단.
