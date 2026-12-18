# MemoMuse Connect (메모뮤즈 커넥트 & 메모뮤즈 HUD)

ESP32 하드웨어 없이 **스마트폰 + MemoMind One 스마트글래스만으로** Muse AI를 호출하고, 안경 광학 디스플레이(560×320)와 음성(TTS)으로 답변을 주고받는 오픈소스 브리지 및 MemoMind 플러그인입니다.

- 🇰🇷 **[한국어 설치 및 사용 매뉴얼](docs/MANUAL_KO.md)**
- 🇺🇸 **[English Installation & User Manual](docs/MANUAL_EN.md)**
- 🎬 **[소개 영상 (Intro Video)](media/memomuse-intro.mp4)**

## 주요 기능
1. **`android-app/` (`메모뮤즈 커넥트`)**
   - `muse-gadget-sdk` 기반 BLE 페어링 v5 (`BlePairingServer.kt`, `PairingSession.kt`)
   - `Noise_XX_25519_AESGCM_SHA256` WebSocket VM 클라이언트 (`NoiseXX.kt`, `MuseVmClient.kt`)
   - 폰 마이크 16kHz WAV 녹음 + 한국어 TTS 음성 안내 + 라이브 대화 루프 (`MuseGadgetManager.kt`)
   - 로컬 HTTP 브리지 `127.0.0.1:18790` (`MuseBridgeServer.kt`)
   - 플러그인 실행/종료 연동 **초경량 대기 ↔ 자동 활성/비활성** 및 부팅 자동 대기(`BootReceiver.kt`)
2. **`memomind-plugin/` & `releases/muse-memomind-hud-1.0.0.mmpkg` (`메모뮤즈 HUD`)**
   - MemoMind Developer App Design System 적용
   - 상태별 24비트 애니메이션 WebP(폰) & 6프레임 녹색 광학 스프라이트(안경 560×320)
   - 테두리 없는 원형 아바타 + 말풍선 UI + 하단 1줄 질문 표기(`주인님: ...`) + 안경 화면 밝기 슬라이더(기본 50%)

## 안경 터치 조작
- **싱글 탭**: 긴 답변 다음 페이지 넘기기
- **더블 탭**: 1회 음성 질문 시작/중지
- **길게 탭**: 라이브 대화 모드 ON/OFF
