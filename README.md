# adwhale-ad-platform

adwhale-sdk-kotlin 리뉴얼과 함께 만드는 광고 서버 (요청 / 노출 / 클릭).

> **빠른 실행·테스트는 [GUIDE.md](GUIDE.md)** — `./scripts/dev.sh up` → `./scripts/dev.sh test` → `./scripts/dev.sh down`

## 목표 구조

```
SDK ──HTTP──▶ ad-api ──▶ Kafka (ad-request / ad-impression / ad-click)
                                  │
                                  ▼
                           ad-log-consumer ──▶ 디스크 로그 파일 ──▶ (이후) 저장소 ──▶ Presto
Dashboard ──▶ API 서버 ──▶ Redis(캐시) ──miss──▶ Presto
```

## 진행 단계

- [x] 1. Kafka 로컬 실행 + 토픽 3개 생성 (Docker Compose)
- [x] 2. Spring Boot 프로젝트 `ad-api` 생성 (Java 25 + Spring Boot 4.1 + Gradle KTS)
- [x] 3. Consumer: 토픽 메시지를 디스크 로그 파일로 저장 (`ad-api/logs/{토픽}/{토픽}-{날짜}.log`)
- [x] 4. API 서버: /v1/ad/request, /impression, /click → Kafka Producer
- [x] 4-1. Consumer 분리: `ad-log-consumer` 별도 앱 (ad-api는 Producer만)
- [x] 4-2. Gradle 멀티 모듈 + 공통 모듈 `ad-common`
- [x] 4-3. DLQ: 처리 실패 메시지를 `{토픽}-dlq` 로 격리
- [x] 4-4. Kafka 장애 시 노출/클릭 API 503 응답 (동기 전송)
- [x] 4-5. 로드밸런서(nginx): localhost:8080 → ad-api :8081 / :8082
- [x] 5-1. MySQL 추가 + 스키마 (ad_event, ad_stats_hourly)
- [x] 5-2. DB Consumer(`ad-db-writer` 그룹): Kafka → MySQL ad_event (배치 + INSERT IGNORE)
- [x] 5-3. 집계 배치 `ad-batch`: 5분마다 최근 2시간 ad_event → ad_stats_hourly 덮어쓰기
- [x] 5-4a-0. Flyway 도입: 스키마 변경을 버전 파일(V1, V2 ...)로 관리 (`ad-db-migration`)
- [x] 5-4a. 노필(10%, 204) + `placement_stats_hourly`(V2) + 지면별 집계 → 필레이트
- [x] 5-4b. `ad-dashboard-api`(:8090) 통계 API 4개 (스펙: `docs/dashboard-spec.md`)
- [x] 5-6. 대시보드 화면 http://localhost:8090 (HTML 1장 + Chart.js)
- [x] 6-1. 로컬 S3(SeaweedFS) + Trino 띄우기, 샘플 파일을 SQL로 조회
- [x] 6-2. ad-log-consumer에 레이크 저장(`ad-lake-writer`) → S3 JSON 파일 (serverTs 기준 파티션)
- [x] 6-3. 레이크 vs `ad_event` 비교 (Trino 페더레이션) — 6-4 전환 전 검증
- [x] 6-4. ad-batch 집계 원본 전환: MySQL ad_event → 레이크(Trino) (`adwhale.batch.source`)
- [ ] 5. Redis
- [ ] 6. 집계 / Presto / 대시보드

## 1단계: Kafka 실행

```bash
docker compose up -d
docker compose ps                     # kafka: healthy, kafka-init: exited (0) 이면 정상
docker compose logs kafka-init        # ad-click / ad-impression / ad-request 가 보이면 토픽 생성 완료
```

Kafka UI: http://localhost:8989

### CLI로 메시지 주고받아 보기

터미널 A (Consumer — 들어오는 메시지를 계속 출력):
```bash
docker exec -it adwhale-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic ad-impression --from-beginning
```

터미널 B (Producer — 한 줄 입력할 때마다 메시지 1건 전송):
```bash
docker exec -it adwhale-kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic ad-impression
```
위 명령을 실행하면 `>` 프롬프트가 뜨고, 그 **안에서** 아래 JSON을 입력한다.
(`>` 는 프롬프트 표시라 직접 치지 않는다. 일반 쉘에서 `> {...}` 를 치면 쉘이 파일을 만들어버림)
```
{"adId":"A001","placementId":"P01","ts":1759450000000}
```

종료: `docker compose down` (데이터까지 지우려면 `docker compose down -v`)

## 2단계: ad-api 실행

```bash
./gradlew :ad-api:bootRun   # 루트에서 실행. 첫 실행은 Gradle 9.5 + 의존성(+필요하면 JDK 25) 다운로드로 몇 분 걸림
```

다른 터미널에서:
```bash
curl http://localhost:8080/ping              # pong
curl http://localhost:8080/actuator/health   # {"status":"UP"}
```

테스트: `./gradlew test` (전체 모듈)

## 3단계: Consumer → 로그 파일

1. `docker compose up -d` 로 Kafka 실행
2. `ad-api` 실행 (IntelliJ ▶ 또는 `./gradlew bootRun`)
   - 시작 로그에 `광고 로그 저장 경로: .../logs` 가 찍힘
   - `auto-offset-reset: earliest` 라서 1단계에서 보낸 테스트 메시지가 먼저 저장됨
3. console-producer로 메시지 전송 (1단계 명령 그대로, 토픽만 바꿔가며)
4. 파일 확인
```bash
ls -R ad-log-consumer/logs
tail -f ad-log-consumer/logs/ad-impression/ad-impression-*.log   # 실시간으로 쌓이는 것 보기
```

## 4단계: API → Kafka → 로그 파일

| API | 하는 일 | 응답 |
|---|---|---|
| `POST /v1/ad/request` | 광고 1개 응답 + `ad-request` 토픽에 기록 | 200 + 광고 정보(requestId 포함) |
| `POST /v1/ad/impression` | `ad-impression` 토픽에 기록 | 202 |
| `POST /v1/ad/click` | `ad-click` 토픽에 기록 | 202 |

`scripts/flow.sh` : 요청 → 노출 → 클릭을 한 번에 보내는 테스트 스크립트

```bash
./scripts/flow.sh          # 1회
./scripts/flow.sh 20       # 20회 반복
```

필수값 누락 테스트 (400 응답):
```bash
curl -i -X POST localhost:8080/v1/ad/impression -H 'Content-Type: application/json' -d '{}'
```

## 4-1단계: Consumer 분리

| 앱 | 역할 | 포트 |
|---|---|---|
| `ad-api` | HTTP 받아서 Kafka로 전송 (Producer) | 8080 |
| `ad-log-consumer` | Kafka에서 읽어서 로그 파일 저장 (Consumer) | 없음 |

IntelliJ에서 루트 폴더(adwhale-ad-platform)를 열면 두 앱이 한 창에서 보임. 또는 터미널 2개에서:
```bash
./gradlew :ad-api:bootRun
./gradlew :ad-log-consumer:bootRun
```
로그 파일 위치: `ad-log-consumer/logs/...`

### Consumer 2개 띄워서 파티션 나눠 받기
```bash
./gradlew :ad-log-consumer:bootJar
cd ad-log-consumer
"$(../gradlew -q -p .. :ad-log-consumer:printJavaLauncher)" -jar build/libs/ad-log-consumer-0.0.1-SNAPSHOT.jar   # 터미널 A
"$(../gradlew -q -p .. :ad-log-consumer:printJavaLauncher)" -jar build/libs/ad-log-consumer-0.0.1-SNAPSHOT.jar   # 터미널 B
```
- 두 번째가 뜨는 순간 리밸런싱 로그(`partitions assigned`)가 찍히고 파티션이 둘로 나뉨
- `../scripts/flow.sh 20` 실행 → 각 터미널에 서로 다른 partition 번호의 메시지만 찍힘
- 하나를 Ctrl+C로 끄면 남은 하나가 모든 파티션을 다시 가져감
- Kafka UI → Consumers → `ad-log-writer` 에서 멤버별 파티션 할당 확인

## 4-2단계: 멀티 모듈 구조

```
adwhale-ad-platform/          ← Gradle 루트 (wrapper, settings, 공통 설정)
├── ad-common/                ← 공통 코드 (순수 Java, Spring 의존성 없음)
│   ├── kafka/AdTopics            토픽 이름
│   └── event/AdRequestEvent      Kafka 메시지 형식
│       event/AdTrackingEvent
├── ad-api/                   ← implementation(project(":ad-common"))
└── ad-log-consumer/          ← implementation(project(":ad-common"))
```

| 명령 (루트에서) | 의미 |
|---|---|
| `./gradlew build` | 전체 모듈 빌드 + 테스트 |
| `./gradlew :ad-api:bootRun` | ad-api만 실행 |
| `./gradlew :ad-log-consumer:bootRun` | ad-log-consumer만 실행 |
| `./gradlew :ad-api:dependencies` | ad-api 의존성 트리 확인 |

## 4-3단계: DLQ (Dead Letter Queue)

```
ad-impression ─▶ ad-log-consumer ─ 성공 ─▶ 로그 파일
                       │
                       └ 실패 ─┬ 잘못된 메시지(JSON 아님, eventId 없음) ─▶ 즉시 ad-impression-dlq
                               └ 그 외 오류(디스크 등) ─ 1초 간격 2번 재시도 ─ 실패 ─▶ ad-impression-dlq
```

토픽 추가 반영 (kafka-init 재실행):
```bash
docker compose up -d --force-recreate kafka-init
docker compose logs kafka-init      # *-dlq 토픽 3개 확인
```

테스트 1 — 잘못된 메시지 (즉시 DLQ):
```bash
./scripts/poison.sh
```

테스트 2 — 일시적 오류 (재시도 후 DLQ):
```bash
F=ad-log-consumer/logs/ad-impression/ad-impression-$(date +%F).log
mkdir -p "$(dirname "$F")" && touch "$F"
chmod 444 "$F"           # 오늘 로그 파일을 읽기 전용으로 → 파일 저장 실패 유도
./scripts/flow.sh 1      # 노출 1건 → 3번 시도(1초 간격) 후 DLQ
chmod 644 "$F"           # 원복
```

DLQ 확인: Kafka UI → Topics → `ad-impression-dlq` → Messages (Headers 탭에 원본 토픽/offset/예외 메시지)

## 4-4단계: Kafka 장애 시 503

| API | Kafka 전송 | Kafka 장애 시 응답 |
|---|---|---|
| `/v1/ad/request` | 비동기 (기다리지 않음) | 200 — 광고는 정상 응답, 요청 로그만 유실 가능 |
| `/v1/ad/impression`, `/click` | 동기 (최대 3초 대기) | **503 + `Retry-After: 5`** → SDK가 재전송 |

```bash
docker compose stop kafka
curl -i -X POST localhost:8080/v1/ad/impression -H 'Content-Type: application/json' \
  -d '{"eventId":"e1","requestId":"r1","adId":"A001","placementId":"P01","deviceId":"d1","clientTs":1}'
# → 약 3초 뒤 HTTP/1.1 503, Retry-After: 5
docker compose start kafka
```

## 4-5단계: 로드밸런서 (nginx)

```
SDK ──▶ localhost:8080 (adwhale-lb, nginx) ──┬──▶ ad-api :8081 ──┐
                                             └──▶ ad-api :8082 ──┴──▶ Kafka ──▶ ad-log-consumer
```

> ad-api 기본 포트가 **8081** 로 바뀜. SDK/스크립트는 계속 8080(로드밸런서)으로 호출.

```bash
docker compose up -d lb          # nginx 실행
./scripts/run-api.sh 8081        # 터미널 A
./scripts/run-api.sh 8082        # 터미널 B
./scripts/lb-test.sh             # 8081 / 8082 번갈아 응답하는지 확인
```

장애 테스트:
1. 터미널 B(8082)를 Ctrl+C로 종료
2. `./scripts/lb-test.sh` → 전부 8081이 응답 (에러 없음)
3. `./scripts/flow.sh 10` → 요청/노출/클릭 정상 처리
4. 8082 다시 실행 → 10초 안에 다시 분배에 포함됨

nginx 설정 변경 후 반영: `docker compose restart lb`

## 5-1단계: MySQL + 스키마

| 테이블 | 용도 | 핵심 |
|---|---|---|
| `ad_event` | 원본 이벤트 (요청/노출/클릭) | `event_id` UNIQUE → `INSERT IGNORE`로 중복 자동 제거 |
| `ad_stats_hourly` | 시간별·광고별·지면별 집계 | PK `(stat_hour, ad_id, placement_id)` → 다시 계산해서 덮어쓰기 |

```bash
docker compose up -d mysql
docker compose ps mysql                                  # healthy 확인
docker exec -it adwhale-mysql mysql -uadwhale -padwhale adwhale -e "SHOW TABLES;"

# 연습 쿼리 (INSERT IGNORE 중복 무시 + 집계 덮어쓰기)
docker exec -i adwhale-mysql mysql -uadwhale -padwhale -t adwhale < mysql/practice.sql
```

- 스키마는 **Flyway로 관리** (5-4a-0단계 참고): `ad-db-migration/src/main/resources/db/migration/V*.sql`
- GUI 접속: host `localhost` / port `3306` / user `adwhale` / password `adwhale` / db `adwhale`

## 5-2단계: Kafka → MySQL

```
                 ┌─ group: ad-log-writer ─▶ AdLogConsumer   ─▶ 로그 파일   (1건씩, 실패 시 DLQ)
ad-* 토픽 ───────┤
                 └─ group: ad-db-writer  ─▶ AdEventDbConsumer ─▶ MySQL ad_event (500건씩, DB 장애 시 무한 재시도)
```

```bash
docker compose up -d mysql
./gradlew :ad-log-consumer:bootRun     # ad-db-writer는 새 그룹 → Kafka에 남아 있는 7일치를 처음부터 읽어 DB에 적재
./scripts/flow.sh 20
docker exec -i adwhale-mysql mysql -uadwhale -padwhale -t adwhale < mysql/check.sql
```

### 실험 1: 같은 메시지를 처음부터 다시 읽어도 DB는 그대로 (INSERT IGNORE)
```bash
# ad-log-consumer 종료 후
docker exec adwhale-kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
  --group ad-db-writer --reset-offsets --to-earliest --all-topics --execute
# ad-log-consumer 다시 실행 → 로그: "신규 0건 / 중복 무시 N건"
```

### 실험 2: DB 장애 → 복구 후 자동 적재
```bash
docker compose stop mysql
./scripts/flow.sh 5                    # API·파일 저장은 정상, DB 저장은 "재시도 N회째" 로그
docker compose start mysql             # 재시도 중이던 배치가 저장됨
```

## 5-3단계: 집계 배치 (ad-batch)

```
ad_event (원본, 1이벤트 = 1행) ──[5분마다, 최근 2시간 GROUP BY]──▶ ad_stats_hourly (시간·광고·지면 = 1행)
```

```bash
./gradlew :ad-batch:bootRun
# 5초 뒤 "시간별 집계 완료: ... 부터 / 집계 행 N개" 로그, 이후 5분마다 반복

docker exec -i adwhale-mysql mysql -uadwhale -padwhale -t adwhale < mysql/stats.sql   # 집계 vs 원본 비교
```

과거 데이터 전체 재집계 (예: 최근 7일 = 168시간):
```bash
./gradlew :ad-batch:bootRun --args='--adwhale.batch.lookback-hours=168'
```

빠르게 반복 확인하고 싶으면 주기를 30초로:
```bash
./gradlew :ad-batch:bootRun --args='--adwhale.batch.interval=PT30S'
```

## 5-4a-0단계: Flyway (DB 스키마 마이그레이션)

```
ad-db-migration/src/main/resources/db/migration/
├── V1__init.sql                 ← ad_event, ad_stats_hourly (원래 mysql/init/01-schema.sql)
└── V2__...sql                   ← 다음 변경은 새 파일로 추가 (적용된 파일은 수정 금지)
```

```bash
./gradlew :ad-db-migration:bootRun      # 또는 ./scripts/dev.sh migrate
# → 아직 안 돌린 V*.sql만 실행하고 종료. 상태 표 + "현재 스키마 버전: N" 출력

# 적용 이력 확인
docker exec -it adwhale-mysql mysql -uadwhale -padwhale adwhale \
  -e "SELECT installed_rank, version, description, type, success, installed_on FROM flyway_schema_history;"
```

- 기존 로컬 DB(테이블은 있는데 Flyway 이력 없음): **BASELINE** 으로 "V1까지 적용됨" 표시만 함 → 데이터 유지
- 새 DB(볼륨 삭제 후): V1부터 실제로 실행되어 테이블 생성
- `./scripts/dev.sh up` 은 앱 시작 전에 마이그레이션을 자동 실행

## 5-4a단계: 노필 + 지면별 집계 (필레이트)

```
ad-api ── 90%: 200 + 광고(A001/A002) ──┐
       └─ 10%: 204 노필 (adId=null) ───┴─▶ ad-request ─▶ ad_event
                                                         │ ad-batch
                         ┌───────────────────────────────┴────────────────────┐
                         ▼                                                    ▼
          ad_stats_hourly (시간×광고×지면)                placement_stats_hourly (시간×지면, V2)
          요청(광고 응답분)·노출·클릭                      전체 요청·광고 응답 요청 → 필레이트
```

```bash
./scripts/dev.sh migrate          # V2__add_placement_stats.sql 적용 (현재 스키마 버전: 2)
./scripts/dev.sh restart          # ad-api / ad-batch 새 코드로 재시작
./scripts/flow.sh 20              # "노필(204)" 줄이 약 10% 보임
docker exec -i adwhale-mysql mysql -uadwhale -padwhale -t adwhale < mysql/stats.sql   # 3) 필레이트 ≈ 90%
```

## 5-4b단계: 대시보드 통계 API (ad-dashboard-api :8090)

| API | 용도 (스펙 4번 화면) |
|---|---|
| `GET /v1/stats/filters` | A. 필터 선택지 (광고·지면 목록) |
| `GET /v1/stats/summary?from&to[&adId][&placementId]` | B. KPI 카드 |
| `GET /v1/stats/timeseries?from&to&granularity=hour\|day[...]` | C. 추이 차트 (빈 구간 0 채움) |
| `GET /v1/stats/breakdown?from&to&by=ad\|placement\|ad_placement[...]` | D. 상세 테이블 |

```bash
./scripts/dashboard-test.sh       # API 4개 + 에러 케이스(400) 한 번에 호출
./scripts/dashboard-test.sh A001  # 광고 필터 → totalRequests/fillRate 가 null
```

## 5-6단계: 대시보드 화면

```
http://localhost:8090      ← ad-dashboard-api가 화면(static/index.html)과 API를 같이 제공 (CORS 불필요)
```

| 영역 | 내용 |
|---|---|
| A. 필터 | 오늘 / 어제 / 최근 7일 / 직접 선택, 광고·지면 선택 |
| B. KPI | 전체 요청, 필레이트, 노출, 클릭, CTR, 노출률 (광고 필터 시 요청·필레이트는 "-") |
| C. 추이 | 노출·클릭(막대), CTR·필레이트(선) — 지표마다 별도 차트. 1일 = 시간별, 2일 이상 = 일별 |
| D. 상세 | 광고 × 지면 / 광고 / 지면 기준 표, 컬럼 클릭으로 정렬 |

- Chart.js를 CDN에서 불러오므로 인터넷 연결 필요
- 다크 모드: Mac 시스템 설정을 따라감
- 화면만 고쳤을 때: `./scripts/dev.sh restart` (static 파일도 jar에 포함되므로 다시 빌드)

## 6단계: 데이터 레이크 (로컬 S3 + Trino) — ad_event를 파일 저장소로 대체

```
목표:  Kafka ─▶ ad-log-consumer ─▶ S3(로컬: SeaweedFS) 원본 파일 ─▶ Trino 집계 ─▶ MySQL ad_stats_hourly ─▶ 대시보드
       (ad_event 테이블과 ad-db-writer는 마지막에 제거)
```

| 세부 단계 | 내용 |
|---|---|
| 6-1 | 로컬 S3(SeaweedFS) + Trino 띄우기, 샘플 파일을 SQL로 조회 |
| 6-2 | ad-log-consumer에 레이크 저장(`ad-lake-writer` 그룹) 추가 → S3에 JSON 파일 |
| 6-3 | 레이크 vs `ad_event` 건수 비교 (Trino에서 한 쿼리로) |
| **6-4** | ad-batch가 집계 원본을 MySQL `ad_event` → Trino(레이크)로 전환 ← 지금 |
| 6-5 | `ad_event` / `ad-db-writer` 제거 (Flyway V3) — "넓혔다 좁히기"의 좁히기 |

### 6-1단계

```bash
docker compose up -d            # seaweedfs, s3-init(버킷 생성), trino 추가됨 (trino는 뜨는 데 30초 정도)
docker compose ps trino         # (healthy) 확인
./scripts/lake-test.sh          # 샘플 업로드 → 테이블 정의 → SQL 조회 → MySQL과 비교
```

| 주소 | 용도 |
|---|---|
| http://localhost:8888/buckets/adwhale-lake/ | SeaweedFS Filer UI — 버킷 안 파일 보기 |
| localhost:8333 | S3 API (키 `adwhale` / `adwhale-secret`, path-style) |
| http://localhost:8085 | Trino UI — 실행 중/완료된 쿼리 보기 (아무 이름으로 로그인) |
| `docker exec -it adwhale-trino trino` | Trino SQL 콘솔 (`SHOW CATALOGS;`, `SELECT * FROM lake.ads.raw_events LIMIT 5;`) |

### 6-2단계: Kafka → S3 (ad-lake-writer)

```
                 ┌─ ad-log-writer  ─▶ 로컬 로그 파일 (DLQ 담당)
ad-* 토픽 ───────┼─ ad-db-writer   ─▶ MySQL ad_event        (6-5에서 제거 예정)
                 └─ ad-lake-writer ─▶ S3 raw/events/event_type=*/dt=*/hour=*/part-*.json   ← 신규
```

```bash
./scripts/dev.sh restart          # ad-log-consumer 새 코드 (ad-lake-writer는 새 그룹 → Kafka 7일치부터 적재)
./scripts/flow.sh 20
./scripts/lake-check.sh           # S3 파일 목록 → 파티션 등록 → 시간대별 건수
```

- 파일은 최대 10초 단위로 모아서 업로드 (작은 파일 문제 완화)
- 파티션(dt, hour)은 이벤트의 `serverTs` 기준 → 늦게 처리해도 원래 시간대 폴더로

### 6-3단계: 레이크 vs ad_event 비교 (전환 전 검증)

원본 저장소를 바꾸기 전에 **새 저장소(레이크)가 기존(ad_event)과 같은 데이터를 갖고 있는지** 먼저 확인한다.
실무에서 저장소를 이전할 때 거치는 단계 (두 군데에 같이 쓰면서 비교 → 같으면 전환 → 옛 것 제거).

```bash
./scripts/flow.sh 20
sleep 15                          # 레이크는 최대 10초씩 모아서 업로드
./scripts/lake-compare.sh         # [1] 날짜별 [2] 오늘 시간대별 [3] 한쪽에만 있는 eventId
```

- SQL: `trino/sql/02-compare-lake-mysql.sql` — `lake.ads.raw_events`(S3 파일)와 `mysql.adwhale.ad_event`를 **한 쿼리에서 조인**
- 비교 기준은 `count(DISTINCT eventid)` (레이크 파일엔 중복 줄이 있을 수 있음)
- 통과 기준: Kafka 보관 기간(7일) 안의 날짜가 모두 `OK` → 6-4(집계 원본 전환) 진행

### 6-4단계: 집계 원본 전환 (ad_event → 레이크)

```
전:  ad-batch ── INSERT … SELECT (MySQL 안에서) ──────────────────────▶ ad_stats_hourly
후:  ad-batch ── Trino: S3 파일 집계(DISTINCT eventid) ── MySQL에 덮어쓰기 ─▶ ad_stats_hourly / placement_stats_hourly
```

```bash
# 6-1 샘플 파일 정리 (집계에 섞이지 않게)
docker run --rm --network adwhale_default -e AWS_ACCESS_KEY_ID=adwhale -e AWS_SECRET_ACCESS_KEY=adwhale-secret \
  -e AWS_DEFAULT_REGION=us-east-1 amazon/aws-cli --endpoint-url http://seaweedfs:8333 \
  s3 rm --recursive s3://adwhale-lake/raw/events/ --exclude "*" --include "*/sample.json"

./scripts/dev.sh restart            # ad-batch 로그: "시간별 집계 완료[lake]", "레이크 집계: Trino 조회 …ms"
./scripts/flow.sh 20 && sleep 45    # 레이크 업로드(≤10초) + 배치 주기(30초)
docker exec -i adwhale-mysql mysql -uadwhale -padwhale -t adwhale < mysql/stats.sql   # [1] 집계(레이크 기반) = [2] ad_event 직접 계산 이면 OK
```

- 되돌리기: `adwhale.batch.source: mysql` (설정 한 줄) → 문제가 생기면 즉시 예전 방식으로 복귀 가능 (전환 기간의 안전장치)
- 과거 구간 재집계: `--adwhale.batch.lookback-hours=168` (레이크에 있는 7일치)
- Trino UI(http://localhost:8085)에서 사용자 `ad-batch`의 쿼리가 30초마다 보임

