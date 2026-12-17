# 그리드봇 (GridBot)

격자 미니맵 자동 진행 앱. 접근성 서비스 하나로 화면 캡처 · 탭 · 시작/정지 버튼을 처리합니다.

- `planner/GridPlanner.kt` : 경로 계산 (칩 필수, 아이템은 우회가 비효율적일 때만)
- `vision/ScreenReader.kt` : 화면 → 격자/숫자 인식
- `app/BotService.kt` : 캡처 → 계획 → 한 동작 → 대기 반복, 오버레이 버튼
- `app/MainActivity.kt` : 권한 안내 화면

APK는 GitHub Actions(`.github/workflows/build.yml`)가 push할 때마다 자동으로 빌드합니다.
Actions 탭 → 최신 실행 → 아래 Artifacts의 `GridBot-apk`를 내려받으세요.
