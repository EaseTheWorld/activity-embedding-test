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
    participant Svc as HostBackgroundSurfaceService (호스트 AIDL)
    participant D1 as Detail1 (호스트, 배경선택 UI)
    participant D2 as Detail2 (외부 APK, SurfaceView)

    D2->>Svc: 1. onCreate -> bindService(BIND_AUTO_CREATE) + surfaceChanged -> createBgSurface()
    Svc-->>D2: SurfaceControlViewHost 생성 & hostedExternalBgs[id] 등록 -> SurfacePackage 반환
    D2->>D2: surfaceView.setChildSurfacePackage(pkg)

    Note over D1,D2: Detail2 위에 Detail1 푸시 (Detail2 정상 onStop)
    D2->>Svc: 2. onStop -> setSurfaceVisible(id, false)

    Note over D1: 사용자가 Detail1에서 배경 변경 (SharedPreferences 영속화)
    D1->>Svc: 3. setStyle(STATIC_DRAWABLE / ANIMATED_FLOW)
    Svc->>Svc: 3a. 숨겨진 Detail2 SCVH 미리 invalidate() (버퍼 선갱신, 외부 IPC 없음)
    Svc->>List: 3b. 공개 SurfaceSyncGroup(List + Detail1) -> 0프레임 동시 전환
    Svc->>D1: 3b. 공개 SurfaceSyncGroup(List + Detail1) -> 0프레임 동시 전환

    Note over D1,D2: 사용자가 Back 키 입력 (Detail1 종료 -> Detail2 노출)
    Note over D2: 4. SCVH 버퍼가 이미 새 배경이므로 복귀 첫 프레임부터 즉시 표시 (0 Stale Frame)
    D2->>Svc: 5. onStart -> setSurfaceVisible(id, true)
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

1. **외부앱 `SurfacePackage`는 `bindService(BIND_AUTO_CREATE)` + AIDL 정석 구조로 수신**
   - `startActivity()` 시점의 `Intent`에는 `SurfacePackage`를 실어줄 수 없다 (`SurfaceView.hostToken`과 최종 크기·좌표가 아직 존재하지 않으며, Process Death 복원 시 `Intent` 내 Binder/Surface가 무효화됨).
   - `ContentProvider` 대신 **`bindService(Context.BIND_AUTO_CREATE)` + AIDL(`IBackgroundSurfaceService`)**을 사용하면:
     - Narrow 모드에서 `Detail2`(외부앱)만 오래 포그라운드에 떠 있어도 호스트 프로세스가 LMK에 의해 죽지 않도록 우선순위가 유지된다.
     - 호스트 프로세스가 비정상 종료되어도 `onBindingDied()` 콜백으로 즉시 재바인딩 및 `SurfacePackage` 재부착이 가능하다.
     - `onServiceConnected()`와 `surfaceChanged()`의 비동기 순서를 단일 `syncSurfaceWithService()`에서 조율하고, 리사이즈/회전 시 `relayoutBgSurface()`를 호출한다.
   - **Process Death 복원**: 호스트 `HostScvhController`가 현재 스타일(`OFF` / `STATIC_DRAWABLE` / `ANIMATED_FLOW`)을 `SharedPreferences`에 영속화해 두므로, Narrow 모드에서 `Detail2`만 복원되어 호스트가 `bindService`로 콜드 스타트되어도 직전 배경이 그대로 복원된다.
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
7. **Process Death 복원(`Detail1`에서 배경 변경 → 외부앱 `Detail2` 프로세스 종료 → Back 복귀) 실측 및 Starting Window 가이드**
   - 에뮬레이터에서 `Detail1` 배경 변경(`ANIMATED_FLOW` → `STATIC_DRAWABLE`) 후 `adb shell am kill com.example.carsettings.light`로 외부앱 프로세스를 종료하고 Recents 복귀 → Back을 수행한 결과:
     - 호스트 `linkToDeath`가 구 SCVH를 즉시 해제(누수 0), 새 PID로 부활한 `Detail2`가 `bindService` → `createBgSurface()`로 최신 배경(`STATIC_DRAWABLE`)을 **추가 코드 없이 자동 복원**함.
   - 단, 죽었던 외부앱이 콜드 스타트되는 동안 안드로이드 기본 Starting Window(흰색 `windowBackground`)가 우측 영역에 노출됨.
   - **임베딩 전용 외부 Detail Activity에 `android:windowDisablePreview="true"` 적용 비교 실측** (디버그 APK 에뮬레이터 기준):
     - 적용 전: Back 입력 → 즉시(~0.1초) 흰 화면 노출(27프레임 / ~2.9초) → `Detail2` 표시 (총 ~3.1초)
     - 적용 후: Back 입력 → `Detail1` 유지 → `Detail2` 한 번에 표시 (흰 화면 **0프레임**, 총 ~2.0초 — **실제 로딩 속도는 느려지지 않음**)
   - **적용 판단 기준** (앱 최초 진입 첫 Detail이 항상 내부앱인 구조 기준):
     - 런처 Cold Start 및 외부앱 생존 시 일반 전환에는 **영향 0%**. 오직 **외부앱 프로세스 부활(Process Restore) 시점**에만 체감 반응성 트레이드오프가 발생함.
     - 릴리즈 빌드(R8 + Baseline Profile)에서 외부앱 부활이 **~200~300ms 이내**라면 `windowDisablePreview="true"`가 흰 화면 번쩍임 없이 가장 깔끔함.
     - 외부앱 부활이 **500ms~1초 이상** 걸리는 무거운 APK라면 Back 무반응으로 느껴질 수 있으므로 `windowDisablePreview` 대신 앱 배경 톤과 어울리는 `windowBackground` 색상을 지정하는 편이 안전함.
     - *(참고: Android 12+ `SplashScreen` API는 Task Root/런처 진입 전용이므로 임베딩된 Secondary 외부 Detail의 Back 복원에는 해당하지 않음)*
8. **리사이즈 시 `SurfaceSyncGroup.add(SurfacePackage, Runnable)` 적용 기준 (A/B 실측)**
   - AOSP `SurfaceSyncGroup.md`의 크로스-프로세스 리사이즈 패턴(`syncGroup.add(surfacePackage) { service.relayoutBgSurface(...) }`)을 `Wide(2560x1600) ↔ Narrow(1080x1920)` 전환에서 A/B 비교한 결과, **적용 전·후 모두 배경 잘림/빈 틈 0프레임으로 결과 차이가 없었음** (Fold/Unfold 전환 시 Android Shell Transition이 리사이즈 완료까지 화면을 덮어주기 때문).
   - 따라서 **Fold/Unfold 등 고정 레이아웃 전환만 있는 환경**에서는 단순 `oneway relayoutBgSurface()`로 유지하는 편이 간결함.
   - **정말 필요한 경우**: **Split 분할선 실시간 드래그**나 **Freeform 창 드래그 리사이즈**처럼 Shell Transition 없이 매 프레임 연속으로 창 크기가 변하는 환경을 지원할 때만 `SurfaceSyncGroup.add(surfacePackage, ...)`를 적용한다.

### 5.1 IPC 전환 비교: 이전 (`ContentProvider.call`) vs 현재 (`bindService` + AIDL)

| 항목 | 이전 (`ContentProvider.call`) | 현재 (`bindService` + `IBackgroundSurfaceService.aidl`) |
|---|---|---|
| **호스트 컴포넌트** | `HostSharedBackgroundProvider` | `HostBackgroundSurfaceService` (`exported="true"`) |
| **Narrow 모드 호스트 생존성 (LMK)** | `call()` 종료 후 바인딩 해제 → 외부앱만 오래 켜두면 호스트가 LMK에 종료될 수 있음 | **`BIND_AUTO_CREATE`로 외부앱과 프로세스 우선순위 결합 → LMK 방어** |
| **호스트 크래시 복구** | 외부앱이 호스트 사망을 즉시 감지하기 어려움 | **`onBindingDied()`로 즉시 감지 → 자동 재바인딩 및 `SurfacePackage` 재부착** |
| **Process Death 상태 복원** | 메모리 변수 초기화 위험 | **`SharedPreferences` 영속화 + `ensureLoaded()`로 콜드 스타트 시 스타일 자동 복원** |
| **인터페이스 안정성** | 문자열 키 기반 `Bundle` | **타입 안전한 AIDL 메서드 계약** |
| **구현 복잡도** | 낮음 (동기 1줄 호출) | 중간 (`ServiceConnection` + `onServiceConnected`/`surfaceChanged` 동기화 함수 `syncSurfaceWithService()` 필요) |
| **렌더링/프레임 동기화 품질** | 0px / 0프레임 | **동일 (Regression 없음 — AIDL 흐름 애니메이션 79/79 프레임 `maxDiffPx = 0px` 실측 통과)** |

---

## 6. 타이틀바 좌측 원격 버튼 (`RemoteViews` via `startActivity` Intent)

공유 배경과 별개로, Foldable 등에서 **가로폭이 좁아져(Narrow) `ListActivity`가 숨겨질 때 `Detail1`(내부) 및 `Detail2`(외부) Compose 타이틀바 맨 왼쪽에 호스트 소유의 `"More 아이콘 + 현재 Detail 제목"` 버튼**을 표시하고(클릭 시 `ListOverlayActivity` 실행), **가로폭이 넓어지면(Wide) 숨기면서 오른쪽 영역이 자동으로 당겨지게** 하는 패턴을 함께 검증했습니다.

### 6.1 왜 타이틀바 버튼에는 `SurfaceView`가 아니라 `RemoteViews`인가?

| 비교 항목 | `RemoteViews` + Compose `AndroidView` | `SurfaceControlViewHost` + `SurfaceView` |
|---|---|---|
| **우측 영역 밀림/당겨짐 (`wrap_content` / 숨김)** | **자동 지원** (일반 View로 inflate되어 Compose `Row`가 즉시 재측정) | **까다로움** (`wrap_content` 불가 → 호스트 크기 계산 + IPC + `relayout` 왕복 필요) |
| **전달 방식 (`startActivity` Intent)** | **가능** (`RemoteViews`는 순수 Parcelable → 추가 IPC·Provider 불필요, Process Death 안전) | **불가** (`hostToken` 및 최종 크기/좌표가 실행 전 미확정) |
| **클릭 → `ListOverlayActivity`** | `PendingIntent` 내장 (`exported="false"`여도 호스트 권한으로 안전 실행) | 호스트가 터치 직접 처리 (`InputTransferToken` 필요) |
| **적합한 용도** | **타이틀바 좌측 버튼** (정적·`wrap_content` 리플로우 필요) | **좌/우 공유 배경** (0프레임 동기화·Back 선갱신·흐름 애니메이션) |

### 6.2 배경을 `RemoteViews`로 하지 않은 이유 정리 (`remoteviews_bg_experiment` 실측 결과 포함)

별도 실험 브랜치(`remoteviews_bg_experiment`)에서 실제로 **`SurfaceView`·`SCVH`·`bindService` 없이 `RemoteViews` + `@hide ISurfaceSyncGroup`만으로 공유 배경을 구현·검증(`Pixel_Tablet`, API 37)**한 결과:

- **가능했던 것**:
  1. **Parcelable 용량 제한**: `@DrawableRes` ID(`setImageViewResource` / `Icon.createWithResource`)만 넘기면 해결.
  2. **좌·우 0px 정렬**: 외부앱이 전체 화면 크기 `FrameLayout`을 `(-offsetX, -offsetY)`로 이동시켜 `RemoteViews`를 inflate/reapply하면 정적 배경 0px 연속 렌더링 가능.
  3. **0프레임 동시 전환 & Back 복귀 0 Stale Frame**: 외부앱의 기존 `ContentProvider.call()`로 새 `RemoteViews` + `@hide ISurfaceSyncGroup` 핸들을 전달하면 5/5 토글 0프레임 동기화 성공. `Detail1`에서 배경 변경 시 `STOPPED` 상태인 `Detail2`에 미리 `reapply()`해 두면 Back 복귀 시에도 0 Stale Frame(`ON→OFF` 16/16, `OFF→ON` 15/15 프레임) 달성.

- **실측에서 드러난 결정적 한계 (SCVH 대비 열위)**:
  1. **Process Restore(프로세스 복원) 시 양방향 IPC 필요 → 단순함 이점 소멸**:
     - `Detail1`에서 배경 변경 후 앱이 백그라운드로 갔다가 `Detail2`(외부) 프로세스가 LMK로 종료된 뒤 Back으로 복원되면, `Detail2` 메모리의 최신 `RemoteViews`가 사라져 `startActivity` Intent의 **구버전 `RemoteViews`**가 다시 표시됨.
     - 이를 막으려면 실시간 변경용 **Push**(호스트 → 외부앱 `ContentProvider.call`) 외에, 복원 시 최신 상태를 가져오는 **Pull**(외부앱 → 호스트 `ContentProvider` 또는 `bindService`) 경로까지 **양방향으로 2개** 구현해야 함. 반면 SCVH는 `bindService(AIDL)` **단방향 1개**로 생성·갱신·Process Restore(`SharedPreferences`)가 모두 자동 해결됨.
  2. **`@hide ISurfaceSyncGroup` 의존성**:
     - 호스트뿐만 아니라 **모든 외부앱 APK**에서도 `ISurfaceSyncGroup.addToSync()` (`@hide` API) 접근 권한/빌드 설정이 필요함. (SCVH는 100% 공개 `SurfaceSyncGroup`)
  3. **실전 구현 함정 및 기능 제약**:
     - **`AppCompatActivity` 크래시**: `rv.apply(activityContext, parent)` 시 `AppCompatViewInflater`가 `<ImageView>`를 `AppCompatImageView`로 치환해 `setImageResource(int)`에서 `RemoteViews$ActionException` 발생 → `applicationContext` 사용 필수.
     - **Day ↔ Night 프로세스 간 레이스 컨디션**: API 31+ `RemoteViews.setIcon(id, "setImageIcon", notNight, night)`를 써도, 호스트가 먼저 `onConfigurationChanged`를 받아 `ISurfaceSyncGroup`을 쏘는 시점에 외부앱의 `uiMode`가 아직 바뀌지 않아 우측이 주간으로 남는 현상 발생 → 호스트가 `newConfig` 기준으로 `setImageViewIcon(id, Icon.createWithResource(...))`를 직접 분기해 보내야 동시 전환됨.
     - **배경 애니메이션 불가**: 매 프레임 IPC + `RemoteViews` 전송이 불가능해 60fps 흐름 애니메이션 구현 불가.

| 항목 | 채택안: `SCVH` (`shared_background_experiment`) | 비교 실험: `RemoteViews + ISurfaceSyncGroup` (`remoteviews_bg_experiment`) |
|---|---|---|
| **IPC 경로** | **단방향 1개** (`bindService` + AIDL) | **양방향 2개** 필요 (`Push` + Process Restore용 `Pull`) |
| **필요 API** | **100% 공개 API** (`SurfaceSyncGroup`) | 호스트 + 모든 외부앱에 **`@hide ISurfaceSyncGroup`** 필요 |
| **Day / Night 동기화** | 호스트 캐시 1줄 초기화로 좌·우 즉시 동기화 | `AppCompatImageView` 회피 + 호스트 주도 `setImageViewIcon` 분기 필요 |
| **60fps 배경 애니메이션** | **가능** (0px 동기화 검증) | 불가 |
| **Process Restore** | `bindService` → `SharedPreferences`로 **자동 복원** | 별도 Pull 경로 구현 필수 |

### 6.3 구현 요약 (`@StringRes` 리소스 ID 전달 + 로컬 가로폭 자동 토글)

- **넘기는 쪽 (호스트)**: `HostHeaderRemoteViewsFactory.create(context, R.string.remote_title_detail2)`
  - `rv.setInt(R.id.tvRemoteMenuText, "setText", titleResId)`: 문자열 대신 `@StringRes` ID를 전달(`TextView.setText(int)`는 `@RemotableViewMethod`)해 외부앱에서도 호스트 Resources 및 현재 Locale로 동적 해석.
  - `rv.setOnClickPendingIntent(R.id.remoteTitleLeadingRoot, pi)`: 호스트의 `ListOverlayActivity` 실행용 `PendingIntent` 내장.
  - `startActivity` Intent에 `EXTRA_HEADER_REMOTE_VIEWS`와 `EXTRA_HEADER_BREAKPOINT_DP`(예: `840`)를 실어 전달.
- **받는 쪽 (내부 `Detail1` / 외부 `Detail2` Compose)**:
  - `onCreate()`에서 `intent.getParcelableExtra(..., RemoteViews::class.java)`로 1회 수신 (`ContentProvider`/`ContentObserver` 불필요).
  - `WindowMetricsCalculator.computeMaximumWindowMetrics(this)`로 전체 디스플레이 폭을 계산해 `isNarrow = maxWidthDp < breakpointDp`를 `onCreate` & `onConfigurationChanged`에서 갱신.
  - Compose `Row`에서 `if (isNarrow && remoteViews != null) { AndroidView(Modifier.wrapContentSize()) { ... } }`로 조건부 렌더링 → Narrow(`540dp`)에서는 표시되어 오른쪽 영역을 밀고, Wide(`1280dp`)에서는 숨겨져 오른쪽 영역이 맨 왼쪽까지 자동 당겨짐.

---

## 7. 리팩토링 안전망: 결정적 `androidTest` 검증 가이드 (`ScvhSurfaceSyncTest`)

정적 배경을 단순히 토글해 스크린샷만 비교하면, `SurfaceSyncGroup`이 빠져도 두 뷰가 같은 VSYNC 루프에 우연히 함께 그려져 **거짓 통과(False Positive)**할 수 있습니다. 이를 막기 위해 Android CTS `SurfaceSyncGroupTest`와 동일한 **2번째 뷰 `onDraw()` 지연 + `UiAutomation.takeScreenshot()`** 기법으로 `SurfaceSyncGroup`과 `markSyncReady()` 누락을 **100% 결정적**으로 탐지합니다.

### 7.1 동작 원리 (`order == 2` 블로킹)
1. 안드로이드 하드웨어 가속 환경에서 메인 스레드의 `onDraw()`는 DisplayList만 기록하고, 실제 GPU 렌더링과 SurfaceFlinger 제출은 **별도 스레드인 `RenderThread`**가 수행합니다.
2. `@VisibleForTesting` 훅(`HostScvhController.onBeforeDrawForTest`)에서 **어느 쪽이든 2번째로 `onDraw()`에 들어온 보이는 뷰(`windowVisibility == VISIBLE`)**만 `CountDownLatch`로 150ms 붙잡아 두면, 1번째 뷰는 이미 `RenderThread`를 통해 SurfaceFlinger에 새 버퍼를 제출한 상태가 됩니다.
3. **150ms 시점 스크린샷(`UiAutomation.takeScreenshot()`)**:
   - `SurfaceSyncGroup` 정상 → SurfaceFlinger가 1번째 뷰 커밋을 붙잡고 있으므로 **좌·우 모두 `OFF`** (PASS).
   - `SurfaceSyncGroup` 누락 → 1번째 뷰가 혼자 먼저 화면에 나타나 **즉시 FAIL** (Mutation 검증: `leftLum=78.7, rightLum=245.0`).
4. **Latch 해제 후 250ms 시점 스크린샷** (1,000ms 타임아웃 이전):
   - `markSyncReady()` 정상 → **좌·우 모두 `ON`** + Split 경계 `±10px` RGB 오차 `<= 10` (PASS).
   - `markSyncReady()` 누락 → 1초 타임아웃까지 커밋이 막혀 **좌·우 모두 여전히 `OFF` → 즉시 FAIL** (Mutation 검증: `leftLum=245.0`).

### 7.2 포함된 테스트 케이스 ([ScvhSurfaceSyncTest.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/androidTest/java/com/example/lifecycleapp/ScvhSurfaceSyncTest.kt))
1. `testListAndExternalDetail2AtomicSync_catchesMissingSyncGroup_andMissingMarkSyncReady`: **`List` + `Detail2(외부 SCVH)`** 동시성 + 0px 경계 검증
2. `testListAndInternalDetail1AtomicSync_catchesMissingSyncGroup_andMissingMarkSyncReady`: **`List` + `Detail1(내부)`** 동시성 + 0px 경계 검증
3. `testDetail1ChangeAndBack_updatesExternalDetail2WithoutStaleBg`: `Detail2(외부)` → `Detail1(내부)` 배경 변경 → Back → `Detail2(외부)` 즉시 반영 검증

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.example.lifecycleapp.ScvhSurfaceSyncTest"
```

---

## 8. 본 저장소 레퍼런스 구현 (`shared_background_experiment`)

- AIDL 계약 (`SurfacePackage` 직접 반환, `clientToken` 키 겸 `linkToDeath` 대상, `oneway` 비블로킹 메서드, `initiallyVisible` 통합): [IBackgroundSurfaceService.aidl](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/aidl/com/example/lifecycleapp/IBackgroundSurfaceService.aidl) (외부앱 동일 사본: [plugin-light/IBackgroundSurfaceService.aidl](file:///c:/Users/user/Documents/antigravity/kind-curie/plugin-light/src/main/aidl/com/example/lifecycleapp/IBackgroundSurfaceService.aidl))
- 호스트 구현 (SCVH Controller + `HostBackgroundSurfaceService` AIDL + `HostHeaderRemoteViewsFactory` + List + 내부 Compose `Detail1`): [ScvhSharedBackgroundTestActivities.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/ScvhSharedBackgroundTestActivities.kt)
- 호스트 전역 Day/Night 설정 감지 통합 (`Application.registerComponentCallbacks`): [LifecycleApp.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/LifecycleApp.kt)
- 외부 APK 구현 (`bindService` AIDL + `SurfaceView` 배경 + Compose 타이틀바 `RemoteViews` 수신 `Detail2`): [ScvhExternalDetail2Activity.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/plugin-light/src/main/java/com/example/feature/light/ScvhExternalDetail2Activity.kt)
- 자동화 검증 테스트 (`androidTest`): [ScvhSurfaceSyncTest.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/androidTest/java/com/example/lifecycleapp/ScvhSurfaceSyncTest.kt)
- 리소스:
  - 단일 공유 배경 Drawable: [bg_shared_feature.xml](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/res/drawable/bg_shared_feature.xml)
  - 타이틀바 `RemoteViews` 레이아웃/배경/문자열: [remote_title_leading.xml](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/res/layout/remote_title_leading.xml), [bg_remote_title_btn.xml](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/res/drawable/bg_remote_title_btn.xml), [strings.xml](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/res/values/strings.xml)
- 비교 실험 코드 (참고용):
  - 대안 2 (`ISurfaceSyncGroup` 크로스-프로세스): [OpaqueSharedBackgroundTestActivities.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/OpaqueSharedBackgroundTestActivities.kt), [ExternalOpaqueBgActivity.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/plugin-light/src/main/java/com/example/feature/light/ExternalOpaqueBgActivity.kt)
  - 대안 1 (`BackgroundActivity` + 동적 `setTranslucent`): [TranslucentDynamicBgTestActivities.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/TranslucentDynamicBgTestActivities.kt)
