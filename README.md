# 서울 문화생활

서울의 전시와 공연을 찾고, 공식 예매 오픈 공지와 시간을 개인 캘린더에 저장하는 모바일 웹 프로젝트입니다. Spring Boot 4.2.0·Java 25·PostgreSQL 17 백엔드와 React·TypeScript·Vite 프론트엔드로 구성합니다.

## 로컬 시작

Java 25, Maven 3.6.3 이상, Node.js 22.12 이상을 준비합니다. 첫 실행에는 Maven과 npm 저장소에 접속할 수 있어야 합니다. 합성 모드에서 테스트 런처가 임시 PostgreSQL을 시작하고 종료합니다. 로컬 PostgreSQL 설치나 서울시·KOPIS 키는 필요하지 않습니다.

백엔드 터미널:

```powershell
cd backend
mvn test
mvn '-Dspring-boot.run.main-class=culture.web.LocalFixtureApplication' test-compile spring-boot:test-run
```

별도 프론트엔드 터미널:

```powershell
cd frontend
npm ci
npm run dev
```

브라우저에서 `http://localhost:5173`을 엽니다. 합성 데이터 날짜는 2026년 12월 22일로 고정됩니다. 이번 주말에는 샘플 전시와 콘서트가 나오고, 수요공연은 12월 23일에만 표시됩니다. 종료할 때 두 터미널에서 Ctrl+C를 누릅니다.

## 실제 API로 로컬 실행

합성 서버를 종료한 뒤 별도 백엔드 터미널에서 실행합니다. `LocalLiveApplication`은 임시 PostgreSQL을 시작해 실제 응답을 수집한 후 8080 포트에서 조회 API를 엽니다. 기본 테스트는 이 런처를 실행하지 않습니다.

```powershell
cd backend
mvn '-Dspring-boot.run.main-class=culture.web.LocalLiveApplication' spring-boot:test-run
```

환경변수 이름

- KOPIS: `KOPIS_API_KEY`, `KOPIS_SYNC_ENABLED`
- 서울시: `SEOUL_API_KEY`, `SEOUL_API_BASE_URL`, `SEOUL_SYNC_ENABLED`

실제 수집을 검증할 때만 같은 백엔드 PowerShell 터미널에서 해당 출처의 키와 활성화 변수를 설정한 뒤 실행합니다. 합성 모드에는 키가 필요하지 않습니다.
서울시 인증 수집은 공식 HTTPS 주소 확인 대기 중입니다.

운영 시작 클래스는 `JDBC_DATABASE_URL`, `DB_USER`, `DB_PASSWORD`로 PostgreSQL에 연결합니다. 활성 출처에 성공 이력이 없으면 기동 후 수집하며 한국 시각 매일 오전 4시에 다시 수집합니다. KOPIS 조회 범위는 서울의 오늘부터 13일 뒤까지입니다. 운영 환경에서 `CULTURE_SYNC_COLLECTION_BUDGET_MINUTES` (기본 20, 허용 1~1439분)로 수집 제한 시간과 오전 4시 이후 스냅샷 신선도 유예를 함께 조정할 수 있습니다.

KOPIS 상세 호출은 두 요청까지 병렬로 실행하며 시작 간격을 제한합니다. 연속 호출 중 정상 상세 주소에서 일시적인 HTTP 400이 관찰되어 상세 요청에 한해 최대 두 번 재시도합니다. 상세 검증이 끝까지 실패하면 기존 스냅샷을 보존합니다.

## 현재 구현

- 합성 서울시 JSON과 KOPIS XML 입력, Flyway 초기 스키마, PostgreSQL 행사 조회.
- 관람일·출처·장르·자치구 탐색, 행사 상세와 공식 링크, URL 역조회.
- 브라우저 개인 예매 일정 저장 및 한국 시각 기준 iCalendar 다운로드.
- 서울시와 KOPIS 페이지 검증, KOPIS 상세와 예매 링크 수집, 출처별 PostgreSQL 잠금과 원자적 스냅샷.
- 수집 시한이 지나면 늦은 응답을 폐기하고 진행 중인 저장을 롤백합니다. 커밋 응답 유실 시 새 연결에서 해당 실행 표식을 조회합니다.
- 기본 통합 테스트는 실제 PostgreSQL과 로컬 전송 프록시를 사용하여 커밋 전달 전 단절, 커밋 반영 후 응답 유실, 잠금 해제 응답 유실을 검증합니다.

전체 원본 감사 테스트와 실기기 모바일 인수, 배포는 후속 범위입니다.
