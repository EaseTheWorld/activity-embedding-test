# Split UI에서 외부 APK까지 하나의 배경을 공유하는 `SurfaceControlViewHost` + `SurfaceSyncGroup` 아키텍처 가이드

> **목적**: 좌측 메뉴(List)와 우측 콘텐츠(Detail)가 별도의 Activity(Activity Embedding / Split UI)로 분리되어 있고 우측에 **외부 APK(타 프로세스) 액티비티**까지 임베딩되는 환경에서, **좌·우를 가로지르는 단일 연속 배경(정적 Drawable 및 흐름 애니메이션)**을 **0px 오차·0프레임 동시 전환·정상 `onStop()` 라이프사이클**로 구현하는 범용 아키텍처와 실측 검증 결과를 정리합니다.

---

## 1. 문제 정의 & 요구사항

1. 특정 기능을 켜면 **좌측 `ListActivity`(35%)와 우측 `DetailActivity`(65%) 전체가 하나의 연속된 Drawable(또는 흐름 애니메이션) 배경**으로 채워져야 한다.
2. 우측 Detail 스택에는 호스트 내부 액티비티(`Detail1`)와 **외부 APK 액티비티(`Detail2`)**가 자유롭게 쌓이고 Back으로 복귀할 수 있어야 한다.
3. `Detail2(외부)` 위에 배경 선택 UI가 있는 `Detail1(내부)`을 띄워 배경을 바꾼 뒤 Back으로 `Detail2(외부)`로 돌아왔을 때, **구버전 배경이 1프레임도 비치지 않고(0 Stale Frame) 즉시 새 배경**이 보여야 한다.
4. 배경 ON/OFF 전환 및 연속 애니메이션 재생 시 좌측과 우측 사이에 **프레임 어긋남(찢어짐/계단 현상)이 없어야** 한다.
5. 백스택 아래의 Detail 액티비티는 정상적으로 `onStop()`에 진입해 GPU Surface 메모리를 해제하고, 이전 Detail의 UI가 비치지 않아야 한다.

---

## 2. 대안 비교 및 에뮬레이터 실측 결과 (`Pixel_Tablet`, API 37)

| 비교 항목 | 대안 1: `BackgroundActivity` + 동적 `setTranslucent()` | 대안 2: 불투명 오프셋 + 외부앱 직접 렌더링 (`ISurfaceSyncGroup`) | **채택안: 불투명 + 호스트 중앙 `SurfaceControlViewHost` + 공개 `SurfaceSyncGroup`** |
|---|---|---|---|
| **좌/우 동시 전환** | OFF→ON 시 **~13프레임(~200ms) 검은 화면 플래시** + Root 슬라이드인 애니메이션 노출 | 0프레임 완벽 (5/5) | **0프레임 완벽 (5/5), 흐름 애니메이션 115/115 프레임 0px 오차** |
| **스택 Detail `onStop()` / 메모리** | 기능 ON 동안 미호출 (Detail당 ~30~48MB Surface 점유) | 정상 `onStop()` | **정상 `onStop()`** |
| **이전 Detail UI 비침** | `onPause()` `INVISIBLE` 우회 필요 | 원천 차단 (0%) | **원천 차단 (0%)** |
| **배경 리소스 관리** | 호스트 1곳 | 호스트 + 모든 외부앱에 코드/리소스 중복 배포 필요 | **호스트 앱 1곳에서 100% 중앙 제어 (외부앱 배경 코드 0줄)** |
| **필요 API** | API 30+ `setTranslucent()` | `@hide` API (`ISurfaceSyncGroup.addToSync`) 필요 | **100% 순수 공개 API (`SurfaceControlViewHost` + `SurfaceSyncGroup`)** |
| **Detail1 변경 → Back → Detail2(외부)** | 즉시 반영 | IPC 상태 동기화 또는 `onStart` 재조회 필요 | **호스트 메모리 내 stopped SCVH 선갱신 → Back 첫 프레임 즉시 반영** |

---

## 3. 핵심 아키텍처 원리

### 3.1 컴포넌트별 레이어 구성
- **`SurfaceView`는 외부 프로세스 액티비티(`Detail2`)에만 필요**하다.
- 내부 액티비티(`List`, `Detail1`)는 이미 호스트 프로세스 안에 있으므로 일반 `View`(또는 Compose `Box` 최하단 배경)로 직접 그린다.

```text
[호스트 프로세스: Host App]                           [외부 프로세스: External APK]
┌───────────────────────────────────────┐            ┌───────────────────────────────┐
│ HostScvhController                    │            │ ExternalDetailActivity (불투명)│
│  ├─ List (내부): 일반 View 배경        │            │  └─ FrameLayout               │
│  ├─ Detail1 (내부): 일반 View 배경     │            │      ├─ [0] SurfaceView ◀─────┼── SurfacePackage 부착
│  └─ SurfaceControlViewHost ───────────┼─(최초 1회)─▶│      └─ [1] ComposeView (투명)│
│      └─ Detail2용 View 배경 (호스트 소유)│   IPC      └───────────────────────────────┘
└───────────────────────────────────────┘
```

### 3.2 좌표 오프셋 연속 렌더링 (0px 경계 일치)
- 호스트의 `SharedDrawableBackgroundView`는 캐싱된 단일 `Drawable`(또는 애니메이션)을 그릴 때 `canvas.translate(-offsetX, -offsetY)` 후 전체 화면 크기(`WindowMetricsCalculator.computeMaximumWindowMetrics`) 기준으로 `drawable.draw(canvas)`를 호출한다.
- 좌측 `List`는 `(0, 0)`, 우측 `Detail`은 `(896, 48)` 등 자신의 화면 좌표를 오프셋으로 사용하므로 Split 경계에서 1px 오차 없이 하나의 배경으로 이어진다.

### 3.3 `Detail2(외부) → Detail1(내부 배경 변경) → Back → Detail2(외부)` 흐름

```mermaid
sequenceDiagram
    participant List as ListActivity (호스트, Left)
    participant Ctrl as HostScvhController (호스트)
    participant D1 as Detail1 (호스트, 배경선택 UI)
    participant D2 as Detail2 (외부 APK, SurfaceView)

    D2->>Ctrl: 1. surfaceChanged -> create_bg_surface(hostToken, size, offset)
    Ctrl-->>D2: SurfaceControlViewHost 생성 & hostedExternalBgs[id] 등록 -> SurfacePackage 반환
    D2->>D2: surfaceView.setChildSurfacePackage(pkg)

    Note over D1,D2: Detail2 위에 Detail1 푸시 (Detail2 정상 onStop)
    D2->>Ctrl: 2. onStop -> set_surface_visible(id, false)

    Note over D1: 사용자가 Detail1에서 배경 변경
    D1->>Ctrl: 3. setStyle(STATIC_DRAWABLE / ANIMATED_FLOW)
    Ctrl->>Ctrl: 3a. 숨겨진 Detail2 SCVH 미리 invalidate() (버퍼 선갱신, 외부 IPC 없음)
    Ctrl->>List: 3b. 공개 SurfaceSyncGroup(List + Detail1) -> 0프레임 동시 전환
    Ctrl->>D1: 3b. 공개 SurfaceSyncGroup(List + Detail1) -> 0프레임 동시 전환

    Note over D1,D2: 사용자가 Back 키 입력 (Detail1 종료 -> Detail2 노출)
    Note over D2: 4. SCVH 버퍼가 이미 새 배경이므로 복귀 첫 프레임부터 즉시 표시 (0 Stale Frame)
    D2->>Ctrl: 5. onStart -> set_surface_visible(id, true)
```

---

## 4. `SurfaceSyncGroup`이 필수인 이유 (실측 근거)

`ListActivity`와 `Detail1`(또는 외부용 `SurfaceControlViewHost`)은 **모두 호스트 프로세스** 안에 있지만, 내부적으로는 **서로 다른 `ViewRootImpl` + 서로 다른 `Surface`(`BLASTBufferQueue`)**를 사용한다.

위→아래로 흐르는 애니메이션(`360 px/s`)에서 Split 경계(`x=886` vs `x=906`)의 수평 바 상단 엣지 Y좌표를 전 프레임 측정한 A/B 결과:

| 조건 | 측정 프레임 수 | 경계 어긋남 (>1px) | 최대 오차 (`maxDiffPx`) |
|---|---|---|---|
| **매 프레임 `SurfaceSyncGroup` 사용** | 115 프레임 | **0 프레임 (0%)** | **0 px** |
| **`SurfaceSyncGroup` 미사용 (단순 `invalidate`)** | 106 프레임 | **17 프레임 (16%)** | **36 px (계단 현상 발생)** |

### 정적 배경과 애니메이션 배경의 통일 설계
- **동기화 경로 통일**: 정적·애니메이션 모두 `invalidateAllSynchronized()`(`SurfaceSyncGroup`) 단일 경로를 사용한다.
- **불필요한 프레임 낭비 방지**:
  - `SharedBackgroundStyle.OFF` / `STATIC_DRAWABLE`: 상태가 바뀔 때만 `invalidateAllSynchronized()`를 **1회** 호출 (`Choreographer` 정지, idle CPU/GPU 0%).
  - `SharedBackgroundStyle.ANIMATED_FLOW`: 활성화된 동안에만 `Choreographer.FrameCallback`이 매 프레임 `invalidateAllSynchronized()` 호출 (종료 시 즉시 정지).

---

## 5. 실전 적용 체크리스트 & 주의사항

1. **외부앱 `SurfacePackage`는 반드시 `surfaceChanged()`에서 Pull 요청**
   - `startActivity()` 시점의 `Intent`에는 `SurfacePackage`를 실어줄 수 없다 (`SurfaceView.hostToken`과 최종 크기·좌표가 아직 존재하지 않으며, Process Death 복원 시 `Intent` 내 Binder/Surface가 무효화됨).
   - `surfaceChanged()`에서 최초 호출 시 `create_bg_surface`, 이미 토큰이 있을 때(회전/리사이즈)는 `relayout_bg_surface`(`scvh.relayout(w, h)`)를 호출한다.
2. **외부앱 크래시 시 호스트 SCVH 누수 방지 (`linkToDeath`)**
   - 호스트 `createHostedSurface()`에서 외부앱이 전달한 `hostToken.linkToDeath({ releaseHostedSurface(id) }, 0)`를 등록하고, 정상 `releaseHostedSurface()` 시 `unlinkToDeath`한다.
3. **`STOPPED` 상태의 SCVH는 `SurfaceSyncGroup`에서 반드시 제외**
   - 화면에 보이지 않는 `Detail2`의 SCVH를 `SurfaceSyncGroup`에 넣으면 새 프레임 제출을 기다리다 동기화 타임아웃(약 1초)이 걸릴 수 있다.
   - `isVisible == false`인 SCVH는 `SurfaceSyncGroup`에서 빼고 단독 `entry.view.invalidate()`만 호출한다.
4. **단일 Drawable 캐싱**
   - `onDraw()` 내부에서 `Paint`/`Gradient`/`Drawable` 객체를 생성하지 말고, 호스트에서 Drawable 1장을 캐싱해 재사용한다.
5. **Jetpack Compose 적용 가이드**
   - 외부앱은 Activity 루트를 `FrameLayout`으로 두고 index 0에 `SurfaceView`, index 1에 `ComposeView`를 배치한다.
   - Compose 최상위 컨테이너(`Scaffold(containerColor = Color.Transparent)`, `Surface(color = Color.Transparent)`)를 투명으로 고정하면, 기능 OFF 시에도 호스트가 기본 단색을 그려주므로 **외부앱 Compose 코드에는 ON/OFF 분기조차 불필요**하다.
6. **`setZOrderOnTop(false)`**
   - `SurfaceView` 기본값이 `false`(Activity Window 뒤)이므로 별도 호출이 필요 없다. (`true`로 두면 전경 UI를 가리므로 금지)

---

## 6. 본 저장소 레퍼런스 구현 (`shared_background_experiment`)

- 호스트 구현 (Controller + Provider + List + 내부 배경선택 Detail1): [ScvhSharedBackgroundTestActivities.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/ScvhSharedBackgroundTestActivities.kt)
- 외부 APK 구현 (`SurfaceView` + `setChildSurfacePackage` 최소 래퍼): [ScvhExternalDetail2Activity.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/plugin-light/src/main/java/com/example/feature/light/ScvhExternalDetail2Activity.kt)
- 단일 공유 배경 Drawable 리소스: [bg_shared_feature.xml](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/res/drawable/bg_shared_feature.xml)
- 비교 실험 코드 (참고용):
  - 대안 2 (`ISurfaceSyncGroup` 크로스-프로세스): [OpaqueSharedBackgroundTestActivities.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/OpaqueSharedBackgroundTestActivities.kt), [ExternalOpaqueBgActivity.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/plugin-light/src/main/java/com/example/feature/light/ExternalOpaqueBgActivity.kt)
  - 대안 1 (`BackgroundActivity` + 동적 `setTranslucent`): [TranslucentDynamicBgTestActivities.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/TranslucentDynamicBgTestActivities.kt)
