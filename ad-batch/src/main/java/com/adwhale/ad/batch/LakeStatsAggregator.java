package com.adwhale.ad.batch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 6-4: S3 원본 파일을 Trino로 집계해서 MySQL 집계 테이블에 덮어쓴다.
 *
 *   S3 raw/events/... (JSON 파일) ──Trino SQL──▶ 시간·광고·지면별 건수 ──▶ MySQL ad_stats_hourly
 *                                                시간·지면별 건수       ──▶ MySQL placement_stats_hourly
 *
 * MySQL 안에서 끝나던 INSERT ... SELECT 를 "읽기(Trino) + 쓰기(MySQL)" 두 단계로 나눈 것.
 * 대시보드는 여전히 MySQL 집계 테이블만 읽으므로 대시보드 코드는 바뀌지 않는다.
 */
@Component
public class LakeStatsAggregator {

    private static final Logger log = LoggerFactory.getLogger(LakeStatsAggregator.class);
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DT_HOUR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH");

    /**
     * 중복 제거: 레이크 파일은 "최소 한 번 전달"이라 같은 이벤트가 두 줄 있을 수 있음
     *            → DISTINCT로 이벤트당 1행만 남긴 뒤 센다 (MySQL의 event_id UNIQUE 역할)
     * 파티션 필터: dt / hour 는 폴더 이름 → 조건에 맞는 폴더의 파일만 읽음 (최근 2시간이면 파일 몇 개만)
     */
    private static final String DEDUP_CTE = """
            WITH dedup AS (
                SELECT DISTINCT eventid, event_type, adid, placementid, dt, hour
                FROM lake.ads.raw_events
                WHERE dt >= ?
                  AND concat(dt, ' ', hour) >= ?
                  AND placementid IS NOT NULL
            )
            """;

    private static final String AD_STATS_SQL = DEDUP_CTE + """
            SELECT concat(dt, ' ', hour, ':00:00')    AS stat_hour,
                   adid                               AS ad_id,
                   placementid                        AS placement_id,
                   count_if(event_type = 'request')    AS req,
                   count_if(event_type = 'impression') AS imp,
                   count_if(event_type = 'click')      AS clk
            FROM dedup
            WHERE adid IS NOT NULL
            GROUP BY dt, hour, adid, placementid
            """;

    private static final String PLACEMENT_STATS_SQL = DEDUP_CTE + """
            SELECT concat(dt, ' ', hour, ':00:00') AS stat_hour,
                   placementid                     AS placement_id,
                   count(*)                        AS req,
                   count_if(adid IS NOT NULL)      AS fil
            FROM dedup
            WHERE event_type = 'request'
            GROUP BY dt, hour, placementid
            """;

    /** MySQL 8 행 별칭(AS new) 문법: VALUES(col) 대신 new.col 로 새 값을 참조 */
    private static final String AD_UPSERT = """
            INSERT INTO ad_stats_hourly (stat_hour, ad_id, placement_id, requests, impressions, clicks)
            VALUES (?, ?, ?, ?, ?, ?) AS new
            ON DUPLICATE KEY UPDATE requests = new.requests, impressions = new.impressions, clicks = new.clicks
            """;

    private static final String PLACEMENT_UPSERT = """
            INSERT INTO placement_stats_hourly (stat_hour, placement_id, requests, filled)
            VALUES (?, ?, ?, ?) AS new
            ON DUPLICATE KEY UPDATE requests = new.requests, filled = new.filled
            """;

    private record AdStat(String statHour, String adId, String placementId, long req, long imp, long clk) {
    }

    private record PlacementStat(String statHour, String placementId, long req, long fil) {
    }

    private final JdbcTemplate mysql;   // Spring Boot가 만든 기본 DataSource (MySQL)
    private final JdbcTemplate trino;   // 이 클래스 안에서만 쓰는 Trino 연결 (빈으로 등록하지 않음)

    public LakeStatsAggregator(JdbcTemplate mysql,
                               @Value("${adwhale.trino.url}") String trinoUrl,
                               @Value("${adwhale.trino.user}") String trinoUser) {
        this.mysql = mysql;
        // 주의: Trino용 DataSource/JdbcTemplate을 @Bean으로 등록하면 Spring Boot가 "이미 있네" 하고
        //       MySQL용 기본 DataSource를 만들지 않음 → 빈으로 만들지 않고 여기서 직접 생성
        DriverManagerDataSource ds = new DriverManagerDataSource(trinoUrl, trinoUser, null);
        ds.setDriverClassName("io.trino.jdbc.TrinoDriver");
        this.trino = new JdbcTemplate(ds);
    }

    public void aggregate(LocalDateTime from) {
        long t0 = System.currentTimeMillis();

        // 1) 앱이 새로 만든 폴더(dt=, hour=)를 테이블에 등록 → 안 하면 새 시간대 파일이 조회에 안 잡힘
        trino.execute("CALL lake.system.sync_partition_metadata('ads', 'raw_events', 'ADD')");

        // 2) Trino로 집계 (S3 파일 읽기)
        String dt = from.format(DT);
        String dtHour = from.format(DT_HOUR);
        List<AdStat> adStats = trino.query(AD_STATS_SQL,
                (rs, i) -> new AdStat(rs.getString("stat_hour"), rs.getString("ad_id"), rs.getString("placement_id"),
                        rs.getLong("req"), rs.getLong("imp"), rs.getLong("clk")),
                dt, dtHour);
        List<PlacementStat> placementStats = trino.query(PLACEMENT_STATS_SQL,
                (rs, i) -> new PlacementStat(rs.getString("stat_hour"), rs.getString("placement_id"),
                        rs.getLong("req"), rs.getLong("fil")),
                dt, dtHour);
        long t1 = System.currentTimeMillis();

        // 3) MySQL에 덮어쓰기 (여러 행을 한 번에)
        mysql.batchUpdate(AD_UPSERT, adStats, adStats.size(), (ps, r) -> {
            ps.setString(1, r.statHour());
            ps.setString(2, r.adId());
            ps.setString(3, r.placementId());
            ps.setLong(4, r.req());
            ps.setLong(5, r.imp());
            ps.setLong(6, r.clk());
        });
        mysql.batchUpdate(PLACEMENT_UPSERT, placementStats, placementStats.size(), (ps, r) -> {
            ps.setString(1, r.statHour());
            ps.setString(2, r.placementId());
            ps.setLong(3, r.req());
            ps.setLong(4, r.fil());
        });

        log.info("레이크 집계: Trino 조회 {}ms (광고별 {}행, 지면별 {}행) → MySQL 반영 {}ms",
                t1 - t0, adStats.size(), placementStats.size(), System.currentTimeMillis() - t1);
    }
}
