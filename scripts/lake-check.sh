#!/usr/bin/env bash
# 6-2단계 확인: ad-lake-writer가 S3에 쌓은 파일 → Trino에 파티션 등록 → 조회
# 사용법: ./scripts/lake-check.sh [날짜=오늘]
set -euo pipefail
cd "$(dirname "$0")/.."
DT=${1:-$(date +%F)}

aws_s3() {
  docker run --rm -i --network adwhale_default \
    -e AWS_ACCESS_KEY_ID=adwhale -e AWS_SECRET_ACCESS_KEY=adwhale-secret -e AWS_DEFAULT_REGION=us-east-1 \
    amazon/aws-cli --endpoint-url http://seaweedfs:8333 s3 "$@"
}
trino_sql() { docker exec -i adwhale-trino trino --output-format ALIGNED "$@"; }

echo "▶ 1) S3 파일 (최근 10개, $DT)"
aws_s3 ls --recursive s3://adwhale-lake/raw/events/ | grep "dt=$DT" | grep -v sample.json | tail -n 10 || echo "  (없음)"

echo; echo "▶ 2) 새 폴더(파티션)를 Trino 테이블에 등록"
trino_sql --execute "CALL lake.system.sync_partition_metadata('ads', 'raw_events', 'ADD')"

echo; echo "▶ 3) 시간대별 건수 ($DT)"
trino_sql --execute "
SELECT hour, event_type,
       count(*)                AS rows_in_files,
       count(DISTINCT eventid) AS unique_events
FROM lake.ads.raw_events
WHERE dt = '$DT' AND eventid NOT LIKE 's-%'      -- 6-1 샘플 제외
GROUP BY 1, 2
ORDER BY 1 DESC, 2
LIMIT 30"
