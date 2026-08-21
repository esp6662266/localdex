# LocalDex

## v0.3.1

- LocalDex가 휴대폰 오디오를 캡처하거나 재생하지 않도록 변경
- DeX 실행 여부와 관계없이 앱 소리는 휴대폰의 원래 출력 경로를 사용
- 맥 미러링과 함께 사용할 때는 미러링 쪽 `audio-dup`으로 동시 재생

## v0.3.0

- DeX 실행 중 화면 꺼짐 시간을 10분으로 임시 적용하고 종료 시 원래 값 복원
- raw 48 kHz 스테레오 오디오 재생(0.3.1에서 휴대폰 출력 보존을 위해 제거)
- 물리 키보드, 한글 조합 화면 키보드, 클립보드 붙여넣기 지원
- ADB shell 완료 마커로 시작 시 불필요한 5초 대기 제거
- 가상 화면 준비 전 자동 맞춤 오류 알림 방지

Run Samsung DeX **entirely on your phone** — no dock, no cable, no computer, no root.

![The DeX desktop running on-device with several app windows open](docs/images/dex-on-device.jpg)

LocalDex creates a hidden second display on your phone, lets Samsung run the DeX desktop on it, and shows it fullscreen with full mouse-style interaction. Curious how? See the [technical breakdown](docs/TECHNICAL.md).

## Requirements

- Samsung device on **One UI 8 or later** (desktop on virtual displays)
- Android 11+ (wireless debugging)
- Wi-Fi network (wireless debugging needs an active Wi-Fi connection; no data leaves the device — the connection is phone-to-itself)

## Setup

1. Install the APK (`app/build/outputs/apk/release/app-release.apk`).
2. Enable **Developer options** (Settings → About phone → Software information →
   tap *Build number* 7 times).
3. Open LocalDex and follow the checklist:
   - Allow notifications (used to enter the pairing code).
   - Tap **Start Pairing** — LocalDex opens Developer options; go to
     **Wireless debugging → Pair device with pairing code**, then type the
     6-digit code into the LocalDex notification's reply field.
4. Back in LocalDex, leave **Automatically fit rotation and fold state** enabled
   and tap **Start DeX**. Turn it off only when you want a fixed display size.

Pairing is one-time. This local safety build does not request `WRITE_SECURE_SETTINGS`; after a reboot or network change, turn Wireless debugging back on manually if Android disabled it.

Version 0.2.0 targets Android 16 (API 36), uses typed foreground services, and
requests notification permission in context. All user-facing app and notification
text is Korean.

## Usage

- **Automatic fit** is enabled by default. The live DeX display follows the active
  phone screen through rotation and fold/unfold changes without ending the session.
- LocalDex does not force the phone screen to stay awake. The phone's normal display
  timeout and charging policy remain authoritative.
- In manual mode, **Display spec** is `WIDTHxHEIGHT/DPI`. Lower DPI = more desktop
  room; higher DPI = bigger UI.
- **Input is a virtual mouse**: one finger = click and drag (drag window handles to move windows), two fingers = scroll wheel. **Back** (gesture or key) is forwarded to DeX.
- The translucent **✕ button** stops the session (with confirmation). **Tap-and-hold to drag it** anywhere — it starts in the top-right corner.
- Leave the viewer with Home; the session keeps running. Return (or stop) via the **LocalDex notification** — the notification's *Stop* action always ends the session, even if the viewer is gone.

## Viewing DeX from a computer

The virtual display is a normal Android display, so a computer with adb access to the phone can open and interact with the *same* DeX desktop with plain scrcpy:

```sh
scrcpy --display-id=<N>
```

The display id `N` is shown in the LocalDex main screen and in the notification while a session is running (e.g. *"LocalDex is running (display 7)"*).

Alternatively, a computer can create its own DeX virtual display without LocalDex at all: `scrcpy --new-display=1920x1080/240`. 

## Windowed apps / window controls

Apps open as floating windows with a **drag handle** at the top: drag the handle to move, drag edges to resize, tap the handle for minimize / maximize / split-screen. Known quirk: the **split-screen** option in the handle menu moves the app into split-screen on the phone's main screen, not on the DeX display.

## How it works

The interesting parts — the on-device ADB connection, the bundled scrcpy server and custom client, and the one-line trick that brings resizable windows back on One UI 8.5+ — are covered in the [technical breakdown](docs/TECHNICAL.md). Built on [libadb-android](https://github.com/MuntashirAkon/libadb-android) (ADB layer ported from [anyapk](https://github.com/sam1am/anyapk)) and [scrcpy](https://github.com/Genymobile/scrcpy).

## Building

```sh
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew assembleRelease lintRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

If Android or Play Protect asks for confirmation, approve this specific install on
the phone. Do not disable the system package verifier globally.

## Notes & limitations

- Wireless debugging may turn itself off on reboot; this local safety build never re-enables it automatically, so turn it on manually in Developer options.
- Audio stays on the phone (not routed through the session).
- One session at a time.
