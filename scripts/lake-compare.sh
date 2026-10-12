#!/usr/bin/env bash
# 6-3단계: 레이크(S3) 원본 vs MySQL ad_event 건수 비교 (Trino 한 쿼리로 두 저장소 조회)
# 사용법: ./scripts/lake-compare.sh [비교 시작일=7일 전] [시간대별 비교 날짜=오늘]
set -euo pipefail
cd "$(dirname "$0")/.."
FROM=${1:-$(date -v-6d +%F 2>/dev/null || date -d '6 days ago' +%F)}
DT=${2:-$(date +%F)}

trino_sql() { docker exec -i adwhale-trino trino --output-format ALIGNED "$@"; }

echo "▶ 새 폴더(파티션) 등록"
trino_sql --execute "CALL lake.system.sync_partition_metadata('ads', 'raw_events', 'ADD')" >/dev/null

echo "▶ 비교 ($FROM ~ 오늘 / 시간대별: $DT)"
sed -e "s/{FROM}/$FROM/g" -e "s/{DT}/$DT/g" trino/sql/02-compare-lake-mysql.sql | trino_sql

cat <<'MSG'

결과 읽는 법
  [1] status = OK  : 그날 레이크와 MySQL 건수가 같음 (eventId 기준)
      lake_rows > lake_unique : 레이크 파일에 중복 줄이 있음 (재시도 등) → 집계 때 DISTINCT로 걸러짐, 정상
  DIFF가 나오는 흔한 이유
      - 현재 시간대: 레이크는 최대 10초씩 모아서 올림 → 잠시 뒤 다시 실행하면 맞춰짐
      - 오래된 날짜에 mysql만 있음: ad-lake-writer가 처음 붙을 때 Kafka에 남아 있던(7일) 것만 읽을 수 있었음
      - [3]에 eventId가 보이면 그 이벤트를 ad-log-consumer 로그에서 검색해서 원인 확인
MSG
