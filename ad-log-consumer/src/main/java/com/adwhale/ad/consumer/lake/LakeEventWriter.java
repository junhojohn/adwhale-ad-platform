package com.adwhale.ad.consumer.lake;

import com.adwhale.ad.common.kafka.AdTopics;
import com.adwhale.ad.consumer.db.DbConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 요청/노출/클릭 토픽을 읽어서 S3(데이터 레이크)에 JSON Lines 파일로 저장한다. (6-2단계)
 *
 * 저장 위치 (Trino 테이블 lake.ads.raw_events 의 파티션 규칙과 같음):
 *   s3://adwhale-lake/raw/events/event_type=impression/dt=2026-10-12/hour=15/part-20261012151503-1a2b3c4d.json
 *
 * - groupId = ad-lake-writer : 파일 저장(ad-log-writer), DB 저장(ad-db-writer)과 별개로 처음부터 끝까지 읽음
 * - 파티션(dt, hour)은 "처리한 시각"이 아니라 이벤트의 serverTs 기준
 *   → 밀린 메시지를 나중에 처리해도 원래 시간대 폴더에 들어감
 * - 작은 파일 문제: 메시지마다 파일을 만들면 파일 수가 폭발해서 Trino가 느려짐
 *   → 최대 10초 동안 모아서(fetch.max.wait.ms) 한 번에 파일 1개씩 업로드
 * - 실패(S3 장애) 시 DB 저장과 같은 정책: 무한 재시도. 재시도 중 일부 파일이 두 번 올라갈 수 있지만
 *   집계할 때 eventId 중복 제거(count DISTINCT)로 걸러냄 (최소 한 번 전달)
 */
@Component
public class LakeEventWriter {

    private static final Logger log = LoggerFactory.getLogger(LakeEventWriter.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private static final Map<String, String> TOPIC_TO_TYPE = Map.of(
            AdTopics.REQUEST, "request",
            AdTopics.IMPRESSION, "impression",
            AdTopics.CLICK, "click");

    private final S3Client s3;
    private final JsonMapper jsonMapper;
    private final String bucket;
    private final String prefix;

    public LakeEventWriter(S3Client s3, JsonMapper jsonMapper,
                           @Value("${adwhale.lake.bucket}") String bucket,
                           @Value("${adwhale.lake.prefix}") String prefix) {
        this.s3 = s3;
        this.jsonMapper = jsonMapper;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    /** 폴더(파티션) 하나 = event_type + dt + hour */
    private record Partition(String eventType, String dt, String hour) {
        String path() {
            return "event_type=" + eventType + "/dt=" + dt + "/hour=" + hour;
        }
    }

    @KafkaListener(
            id = "ad-lake-writer",
            groupId = "ad-lake-writer",
            topics = {AdTopics.REQUEST, AdTopics.IMPRESSION, AdTopics.CLICK},
            containerFactory = DbConsumerConfig.DB_BATCH_FACTORY,   // 배치 수신 + 무한 재시도 정책 재사용
            properties = {
                    "fetch.min.bytes=1048576",   // 1MB가 모이거나
                    "fetch.max.wait.ms=10000",   // 10초가 지나면 한 번에 받음 → 파일을 크게 만들기 위함
                    "max.poll.records=5000"
            })
    public void consume(List<ConsumerRecord<String, String>> records) {
        Map<Partition, List<String>> byPartition = new LinkedHashMap<>();
        int invalid = 0;

        for (ConsumerRecord<String, String> record : records) {
            Partition partition = partitionOf(record);
            if (partition == null) {
                invalid++;   // 형식 오류는 건너뜀 (DLQ 격리는 파일 저장 쪽 ad-log-writer가 담당)
                continue;
            }
            byPartition.computeIfAbsent(partition, k -> new ArrayList<>()).add(record.value());
        }

        String fileTs = ZonedDateTime.now(KST).format(FILE_TS);
        for (Map.Entry<Partition, List<String>> entry : byPartition.entrySet()) {
            String key = prefix + "/" + entry.getKey().path()
                    + "/part-" + fileTs + "-" + UUID.randomUUID().toString().substring(0, 8) + ".json";
            String body = String.join("\n", entry.getValue()) + "\n";

            // 실패하면 예외 → 배치 전체 재시도 (offset을 넘기지 않으므로 유실 없음)
            s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("application/x-ndjson").build(),
                    RequestBody.fromString(body, StandardCharsets.UTF_8));
        }

        log.info("레이크 저장: 받음 {}건 → 파일 {}개 / 형식 오류 {}건", records.size(), byPartition.size(), invalid);
    }

    /** JSON의 serverTs로 dt/hour를 정함. JSON이 아니거나 serverTs가 없으면 null */
    private Partition partitionOf(ConsumerRecord<String, String> record) {
        String type = TOPIC_TO_TYPE.get(record.topic());
        if (type == null || record.value() == null) {
            return null;
        }
        try {
            JsonNode node = jsonMapper.readTree(record.value());
            long serverTs = node.path("serverTs").asLong(0);
            if (serverTs <= 0 || node.path("eventId").isMissingNode()) {
                return null;
            }
            ZonedDateTime t = Instant.ofEpochMilli(serverTs).atZone(KST);
            return new Partition(type, t.toLocalDate().toString(), String.format("%02d", t.getHour()));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
