-- =====================================================================
-- 6-3: 레이크(S3 파일) vs MySQL ad_event 비교 — Trino 페더레이션
-- scripts/lake-compare.sh 가 {FROM}, {DT} 를 실제 날짜로 바꿔서 실행한다.
--
-- 레이크는 "최소 한 번 전달"이라 같은 이벤트가 파일에 두 번 있을 수 있음
--   → rows_in_files(줄 수)가 아니라 unique_events(eventid 중복 제거)로 비교
-- MySQL ad_event는 event_id UNIQUE라 이미 중복이 제거된 상태
-- =====================================================================

-- [1] 날짜 × 이벤트 종류별 비교
WITH lake AS (
    SELECT dt, event_type,
           count(*)                AS rows_in_files,
           count(DISTINCT eventid) AS unique_events
    FROM lake.ads.raw_events
    WHERE dt >= '{FROM}'
      AND eventid NOT LIKE 's-%'                 -- 6-1 샘플 제외
    GROUP BY 1, 2
),
db AS (
    SELECT format_datetime(server_ts, 'yyyy-MM-dd') AS dt, event_type,
           count(*) AS events
    FROM mysql.adwhale.ad_event
    WHERE server_ts >= TIMESTAMP '{FROM} 00:00:00'
    GROUP BY 1, 2
)
SELECT coalesce(l.dt, d.dt)                 AS dt,
       coalesce(l.event_type, d.event_type) AS event_type,
       d.events                             AS mysql_events,
       l.unique_events                      AS lake_unique,
       l.rows_in_files                      AS lake_rows,
       coalesce(l.unique_events, 0) - coalesce(d.events, 0) AS diff,
       CASE WHEN coalesce(l.unique_events, 0) = coalesce(d.events, 0) THEN 'OK' ELSE 'DIFF' END AS status
FROM lake l
FULL OUTER JOIN db d ON l.dt = d.dt AND l.event_type = d.event_type
ORDER BY 1 DESC, 2;

-- [2] 오늘({DT}) 시간대별 비교
WITH lake AS (
    SELECT hour, event_type, count(DISTINCT eventid) AS unique_events
    FROM lake.ads.raw_events
    WHERE dt = '{DT}' AND eventid NOT LIKE 's-%'
    GROUP BY 1, 2
),
db AS (
    SELECT format_datetime(server_ts, 'HH') AS hour, event_type, count(*) AS events
    FROM mysql.adwhale.ad_event
    WHERE server_ts >= TIMESTAMP '{DT} 00:00:00' AND server_ts < TIMESTAMP '{DT} 00:00:00' + INTERVAL '1' DAY
    GROUP BY 1, 2
)
SELECT coalesce(l.hour, d.hour) AS hour,
       coalesce(l.event_type, d.event_type) AS event_type,
       d.events AS mysql_events,
       l.unique_events AS lake_unique,
       coalesce(l.unique_events, 0) - coalesce(d.events, 0) AS diff
FROM lake l
FULL OUTER JOIN db d ON l.hour = d.hour AND l.event_type = d.event_type
ORDER BY 1 DESC, 2;

-- [3] 차이가 있으면: 한쪽에만 있는 eventId 샘플 (원인 추적용)
SELECT 'lake에만 있음' AS side, l.eventid AS event_id, l.event_type
FROM (SELECT DISTINCT eventid, event_type FROM lake.ads.raw_events
      WHERE dt = '{DT}' AND eventid NOT LIKE 's-%') l
WHERE NOT EXISTS (SELECT 1 FROM mysql.adwhale.ad_event m WHERE m.event_id = l.eventid)
UNION ALL
SELECT 'mysql에만 있음', m.event_id, m.event_type
FROM mysql.adwhale.ad_event m
WHERE m.server_ts >= TIMESTAMP '{DT} 00:00:00' AND m.server_ts < TIMESTAMP '{DT} 00:00:00' + INTERVAL '1' DAY
  AND NOT EXISTS (SELECT 1 FROM lake.ads.raw_events l WHERE l.dt = '{DT}' AND l.eventid = m.event_id)
LIMIT 20;
