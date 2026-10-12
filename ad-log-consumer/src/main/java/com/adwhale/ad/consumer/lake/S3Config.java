package com.adwhale.ad.consumer.lake;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.net.URI;

/**
 * S3 클라이언트 설정
 *
 *   로컬 (SeaweedFS) : endpoint = http://localhost:8333, 고정 키, path-style
 *   진짜 AWS S3      : endpoint = "" → AWS 기본 주소 + AWS 기본 인증(환경변수, ~/.aws, IAM Role 순서로 탐색)
 *
 * 코드는 그대로고 설정값만 바뀐다 → 7단계에서 AWS로 옮길 때 이 파일은 손대지 않아도 됨
 */
@Configuration
public class S3Config {

    @Bean(destroyMethod = "close")
    public S3Client s3Client(
            @Value("${adwhale.lake.endpoint:}") String endpoint,
            @Value("${adwhale.lake.region}") String region,
            @Value("${adwhale.lake.access-key:}") String accessKey,
            @Value("${adwhale.lake.secret-key:}") String secretKey) {

        S3ClientBuilder builder = S3Client.builder().region(Region.of(region));

        if (!endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint))
                    // http://host/버킷/키 형태 (로컬 S3 호환 저장소는 이 방식만 지원하는 경우가 많음)
                    .forcePathStyle(true)
                    // 최신 AWS SDK는 업로드마다 새 체크섬(CRC32 등)을 붙이는데, S3 호환 저장소가 이를 거부하는 경우가 있음
                    // → "필요할 때만" 붙이도록 해서 호환성 확보 (진짜 AWS S3에서는 기본값 그대로 사용)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        }

        if (!accessKey.isBlank()) {
            builder.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
        } else {
            builder.credentialsProvider(DefaultCredentialsProvider.builder().build());
        }
        return builder.build();
    }
}
