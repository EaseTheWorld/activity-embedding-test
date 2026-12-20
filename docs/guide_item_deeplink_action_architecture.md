# Item 키 기반 DeepLink 스크롤·하이라이트 및 제네릭 타입 안전 Action 역직렬화 아키텍처 가이드

> **목적**: 각 설정 아이템이 고유 `key`를 가지고 사전 선언된 상태 없는 `object`(예: `DoorLockRadioItem`, `BrightnessSliderItem`)로 UI 렌더링에 쓰이는 환경에서, `myapp://deeplink/<key>`(스크롤 + 2초 하이라이트) 및 `myapp://deeplink/<key>?action=...`(ViewType별 Action 역직렬화 및 실행)을 **제네릭 타입 안전성(`RadioItem<DoorLock>`)·멀티모듈 `CustomController` 확장성·컴파일 타임 누락 방지**까지 만족하도록 설계한 아키텍처와 대안 비교를 정리합니다.

---

## 1. 요구사항 및 핵심 난제

1. **스크롤 & 2초 하이라이트**: `myapp://deeplink/door_lock` 진입 시 `"door_lock"` 아이템으로 스크롤하고 2초간 하이라이트한다.
2. **ViewType별 Action 실행**: `myapp://deeplink/door_lock?action=set&value=left`, `myapp://deeplink/auto_lock?action=toggle` 등 ViewType마다 다른 Action(`ToggleAction.Toggle`, `RadioAction.Set<T>`, `SliderAction.Adjust`, 커스텀 `SeatMassageAction.Start`)을 역직렬화해 실행한다.
3. **상태 없는 `Item` 유지**: `Item` 자체는 역직렬화 대상이 아니며, 상태 없이 싱글톤 `object`로 사전 선언되어 UI 렌더링에 쓰인다. `Item` 정의에 `Action` 제네릭이 오염되지 않아야 한다.
4. **단일 상태·액션 흐름**: `ItemController`가 `XXItem`을 품은 `XXUiState`를 `StateFlow`로 emit하고, **UI 조작과 딥링크 모두 `controller.handleAction(action)` 단일 진입점**으로 수렴한다.
5. **제네릭 & 멀티모듈 확장성**:
   - `RadioItem<DoorLock>`을 이종 리스트(`List<ItemController<*, *, *>>`)에서 꺼낼 때 JVM 타입 소거(Type Erasure)로 `T`가 지워지는 문제를 unchecked cast 없이 풀어야 한다.
   - 별도 Feature 모듈의 `CustomController` 추가 시 중앙 `DeepLinkActionDispatcher`를 수정하지 않아야 한다(Open-Closed Principle).

---

## 2. 최종 채택 아키텍처 (`deeplink_action_spec_experiment`)

### 2.1 전체 데이터 흐름

```text
myapp://deeplink/door_lock?action=set&value=left
  │
  ▼ DeepLinkUriParser.parse()  (순수 Kotlin, JVM 테스트 가능)
ItemDeepLinkRequest(itemKey="door_lock", queryParams={action="set", value="left"})
  │
  ▼ ItemControllerRegistry.indexOf("door_lock") -> LazyColumn.animateScrollToItem() + 2s Highlight
  │
  ▼ DeepLinkActionDispatcher.dispatch(controller, queryParams)
    1. controller.supportedActions 에서 actionName == "set" 인 ActionSpec 탐색
       (없으면 UnsupportedAction 반환)
    2. spec.decode(queryParams) -> RadioAction.Set(DoorLock.LEFT1)
       (실패하면 InvalidParams 반환)
    3. controller.handleAction(action) -> StateFlow<RadioUiState<DoorLock>> 갱신
```

### 2.2 계층별 역할 분담

1. **`DeepLinkOption` — Option `enum`이 자신의 딥링크 키를 직접 소유**
   - `ValueDecoder`나 외부 별칭 맵 없이, enum 선언부 자체가 Single Source of Truth 역할을 한다.
   ```kotlin
   enum class DoorLock(
       override val deepLinkKey: String,
       override val aliases: Set<String> = emptySet()
   ) : DeepLinkOption {
       LEFT1("left1", aliases = setOf("left")),
       RIGHT1("right1", aliases = setOf("right")),
       LEFT2("left2"),
       RIGHT2("right2")
   }
   ```

2. **`SettingItem` — 순수 불변 메타데이터 (상태 0, `Action` 제네릭 0)**
   ```kotlin
   object DoorLockRadioItem : RadioItem<DoorLock>(
       key = "door_lock",
       title = "Door Lock Zone",
       options = DoorLock.entries // UI 렌더링 & 딥링크 매칭의 단일 소스
   )
   ```

3. **`ActionSpec<out A>` + `actionSpec(...)` DSL — 순수 Action 하위 타입 + 익명 `deepLinkSpecs`**
   - 하위 `data object` / `data class`에는 `companion object`나 딥링크 의존을 넣지 않고, 상위 `sealed interface`의 `companion object`에 `actionSpec(...)` 리스트로 통일한다.
   ```kotlin
   sealed interface ToggleAction : ItemAction {
       data object Toggle : ToggleAction
       data class Set(val enabled: Boolean) : ToggleAction

       companion object {
           val deepLinkSpecs: List<ActionSpec<ToggleAction>> = listOf(
               actionSpec("toggle") { Toggle },
               actionSpec("set") { parseLenientBoolean(it["value"])?.let(::Set) }
           )
       }
   }

   sealed interface RadioAction<out T : DeepLinkOption> : ItemAction {
       data class Set<T : DeepLinkOption>(val value: T) : RadioAction<T>

       companion object {
           fun <T : DeepLinkOption> deepLinkSpecs(options: List<T>): List<ActionSpec<RadioAction<T>>> = listOf(
               actionSpec("set") { params ->
                   val raw = params["value"] ?: return@actionSpec null
                   options.firstOrNull { it.matchesDeepLinkKey(raw) }?.let(::Set)
               }
           )
       }
   }
   ```

4. **`ItemController<S, A>` (2-제네릭) — 표준 인터페이스가 기본 `supportedActions` 제공**
   - `S`(`ItemUiState<I>`)가 이미 `item: I`를 포함하므로 `I` 파라미터를 제거해 `ItemController<S : ItemUiState<*>, A : ItemAction>`으로 경량화하고, `val item get() = uiState.value.item`으로 일원화했다.
   - 반면 제네릭 `A`는 유지하여 `supportedActions: List<ActionSpec<A>>`와 `handleAction(action: A)`가 컴파일 타임에 동일 타입으로 묶이고 `when (action)` exhaustive 체크가 깨지지 않게 보장한다.
   - **표준 컨트롤러**(`ToggleController`, `RadioController<T>`, `SliderController`)를 구현하는 개별 Feature 컨트롤러는 **딥링크 디코딩 코드가 0줄**이다 (`RadioItemController`는 `supportedActions`를 1회 캐싱).
   - **민감한 컨트롤러**는 `supportedActions = ToggleAction.deepLinkSpecs.filter { it.actionName == "set" }`처럼 부분 허용 가능하며, **스크롤+하이라이트 전용 컨트롤러**는 `emptyList()`로 자연스럽게 opt-out한다.
   - **`CustomController`**는 `supportedActions`가 필수 프로퍼티이므로 컴파일 타임에 누락을 방지한다.

5. **결합 없는 `DeepLinkActionDispatcher` + 상태 가드 (`isVisible` / `isEnabled`)**
   - `when (controller)` 분기 **0개**, 구체 컨트롤러 import **0개**, `@Suppress("UNCHECKED_CAST")` **0개**.
   - Kotlin 제네릭 캡처(`fun <A : ItemAction> dispatch(controller: ItemController<*, A>, ...)`)로 타입 안전하게 연결하며, `ItemUiState`의 `isVisible` / `isEnabled`를 검사해 숨김(`ItemHidden`)·비활성(`ItemDisabled`) 상태 변경을 공통 레이어에서 차단한다.

---

## 3. 최종 Feature 단 사용 예시 (`RadioController<DoorLock>`)

```kotlin
class DoorLockController(
    private val doorRepository: DoorRepository,
    scope: CoroutineScope
) : RadioController<DoorLock> {

    override val item = DoorLockRadioItem

    override val uiState: StateFlow<RadioUiState<DoorLock>> =
        doorRepository.doorLockFlow
            .map { selected -> RadioUiState(item = item, selected = selected) }
            .stateIn(scope, SharingStarted.Eagerly, RadioUiState(item, DoorLock.LEFT1))

    // UI 클릭과 딥링크(?action=set&value=left) 모두 타입 안전한 DoorLock으로 도착
    override fun handleAction(action: RadioAction<DoorLock>) {
        when (action) {
            is RadioAction.Set -> doorRepository.setDoorLock(action.value)
        }
    }
    // supportedActions / decode 코드 0줄! (RadioController<T>에서 자동 상속)
}
```

### UI 렌더링에서 제네릭 캡처 (캐스팅 0개)
```kotlin
when (controller) {
    is RadioController<*> -> RadioRow(controller)
}

@Composable
fun <T : DeepLinkOption> RadioRow(controller: RadioController<T>) {
    val state by controller.uiState.collectAsState()
    state.item.options.forEach { option ->
        FilterChip(
            selected = (option == state.selected),
            onClick = { controller.handleAction(RadioAction.Set(option)) },
            label = { Text(state.item.labelOf(option)) }
        )
    }
}
```

> [!TIP]
> 차량 트림이나 주행 상태에 따라 일부 옵션이 동적으로 숨겨지는 경우, `RadioUiState<T>`에 `availableOptions: List<T>`를 두고 `RadioController.supportedActions`를 `RadioAction.deepLinkSpecs(uiState.value.availableOptions)`로 연결하면 숨겨진 옵션으로 들어오는 딥링크도 자동으로 `InvalidParams` 처리된다.

---

## 4. 대안 아키텍처 비교

| 비교 항목 | `sealed + when` Dispatcher | `ActionDecoder<A>` (`deeplink_item_action_experiment`) | **채택: `List<ActionSpec<A>>` (`deeplink_action_spec_experiment`)** | Hilt `@IntoSet` Adapter |
|---|---|---|---|---|
| **표준 컨트롤러 50개 작성량** | 0줄 | 0줄 | **0줄** | 0줄 |
| **멀티모듈 `CustomController` 확장** | 불가/어려움 | 자유 (`Dispatcher` 수정 0줄) | **자유 (`Dispatcher` 수정 0줄)** | 자유 (`@IntoSet` 추가) |
| **`CustomController` 누락 방지** | 컴파일 에러 | 컴파일 에러 | **컴파일 에러** (`supportedActions` 필수) | 런타임 누락 위험 |
| **실패 원인 구분** | 구현 나름 | `DecodeFailed` 1종 | **`UnsupportedAction` vs `InvalidParams` 분리** | 구현 나름 |
| **컨트롤러별 액션 부분 허용** | 불가 | 불가 (All or Nothing) | **가능 (`filter` / `emptyList()`)** | 어려움 |
| **런타임 지원 액션 조회** | 불가 | 불가 (블랙박스 함수) | **`supportedActions.map { it.actionName }` 가능** | 불가 |
| **런타임 캐스팅 (`as?`)** | 0개 | 0개 | **0개** | 필요 |

- 익명 `actionSpec(...)` DSL 적용 후 `ActionDecoder<A>`와 `List<ActionSpec<A>>`의 코드 길이는 거의 동일해졌으며, 같은 단순함으로 **에러 원인 분리 · 부분 허용 · 런타임 조회**를 모두 얻는 `List<ActionSpec<A>>`가 상위 호환이다.

---

## 5. 실전 프로덕션 확장 체크리스트

1. **신규 Action 스펙 누락 방지 UT**: `sealed interface ToggleAction`에 새 하위 타입(예: `Reset`)을 추가하고 `deepLinkSpecs`에 빠뜨리는 실수를 막기 위해, 테스트 전용(`testImplementation`)에서 `ToggleAction::class.sealedSubclasses.size`와 `deepLinkSpecs.size`(+ 의도적 내부 전용 목록)를 대조하는 가드 UT를 둔다.
2. **연속 딥링크 취소 안전성**: 하이라이트 `LaunchedEffect` 키는 `System.currentTimeMillis()` 대신 단조 증가 `eventId`를 사용하고, 하이라이트 도중 새 딥링크가 와도 이전 액션이 유실되지 않도록 실행 타이밍을 설계한다.
3. **멀티 화면 2단계 라우팅 & 비동기 로딩 대기**: `itemKey` → 소속 카테고리/Activity 라우팅 후, 화면 진입 직후 `DataStore`/VHAL 로딩이 끝나 `key`가 리스트에 나타날 때까지 짧은 타임아웃(`withTimeoutOrNull`)으로 대기 후 스크롤한다.
4. **UI 렌더링 인터페이스 분기**: 화면 `when (controller)`는 구현체(`ToggleItemController`)가 아닌 **인터페이스(`ToggleController`, `RadioController<*>`, `SliderController`)**에 매칭해야 Feature 커스텀 구현체가 누락되지 않는다.

---

## 6. 본 저장소 레퍼런스 구현 & 테스트 (`deeplink_action_spec_experiment`)

- 핵심 계약 및 Dispatcher: [ItemDeepLinkContract.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/deeplink/ItemDeepLinkContract.kt)
- 테스트 Activity (표준 Toggle/Radio/Slider + 부분 허용 `ChildLock` + 커스텀 `SeatMassageController`): [DeepLinkItemTestActivity.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/main/java/com/example/lifecycleapp/deeplink/DeepLinkItemTestActivity.kt)
- JVM 단위 테스트 (13/13 PASS): [ItemDeepLinkTest.kt](file:///c:/Users/user/Documents/antigravity/kind-curie/app/src/test/java/com/example/lifecycleapp/deeplink/ItemDeepLinkTest.kt)
- 비교 브랜치 (`ActionDecoder<A>` 버전): `deeplink_item_action_experiment` (`4187de5`)

### 에뮬레이터 테스트 명령어
```powershell
# 1. 스크롤 + 2초 하이라이트 전용 (값 유지)
adb shell "am start -a android.intent.action.VIEW -d 'myapp://deeplink/door_lock'"

# 2. 제네릭 RadioItem<DoorLock> 별칭("left" -> LEFT1) 액션 실행
adb shell "am start -a android.intent.action.VIEW -d 'myapp://deeplink/door_lock?action=set&value=left'"

# 3. ToggleItem data object 액션 실행
adb shell "am start -a android.intent.action.VIEW -d 'myapp://deeplink/auto_lock?action=toggle'"

# 4. 커스텀 SeatMassageController 액션 실행
adb shell "am start -a android.intent.action.VIEW -d 'myapp://deeplink/seat_massage?action=start&intensity=3'"
```
