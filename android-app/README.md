# MuseGlasses (안경 + Meta Muse 자율 에이전트 연동 앱)

스마트글래스의 마이크, 스피커, 터치패드, 전면 카메라를 **Meta Muse 자율 에이전트 (`gadgets.muse.ai`)**와 직접 연동하는 초경량 안드로이드 애플리케이션입니다.

---

## 1. 주요 특징

* **로컬 LLM 완전 제거 (초경량 & 저발열)**:
  * 수 GB 크기의 온디바이스 모델과 GPU 네이티브 라이브러리를 제거하여 스마트폰 발열과 배터리 소모를 혁신적으로 줄였습니다.
* **Meta Muse 자율 에이전트 직결**:
  * 음성 질의응답뿐만 아니라 실시간 웹 검색, 일정 관리, 이메일 요약, 스마트홈 제어(`gadgets.muse.ai` 연동) 등 자율 작업 수행.
* **Look and Ask (비전 AI)**:
  * 안경 1회 탭 또는 음성 명령 시 전면 카메라로 내 시야를 캡처하여 Muse Vision 멀티모달 모델로 전달, 즉시 음성 피드백.
* **핸즈프리 터치 제어**:
  * 프레임 1회 탭: Muse 호출 (Push-to-Talk)
  * 프레임 2회 탭: 말 끊기 (Barge-in / 즉시 음소거)

---

## 2. 프로젝트 구조

```
Muse APK/
├── app/
│   ├── src/main/
│   │   ├── AndroidManifest.xml       # 서비스 및 블루투스/Wi-Fi 권한
│   │   └── java/com/mcnext/museglasses/
│   │       ├── MainActivity.kt        # 설정 및 제어 UI
│   │       ├── Settings.kt            # 기기 및 Muse API 설정
│   │       ├── ai/
│   │       │   └── GlassesVoiceService.kt  # 안경 백그라운드 세션 서비스
│   │       ├── devices/tunebuds/      # 안경 BLE/SPP 통신 프로토콜
│   │       ├── muse/
│   │       │   └── MuseClient.kt      # Meta Muse Realtime & Vision 클라이언트
│   │       └── vision/                # 안경 카메라 사진 촬영/전송 파이프라인
│   └── build.gradle.kts
├── signing/                           # 릴리즈 서명 키
└── README.md
```

---

## 3. 빌드 방법

```powershell
./gradlew assembleDebug
# 또는 릴리즈 빌드
./gradlew assembleRelease
```
