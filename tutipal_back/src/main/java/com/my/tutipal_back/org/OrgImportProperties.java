package com.my.tutipal_back.org;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * PT-136 app.org.import.*
 * <ul>
 *   <li>maxFileSize: 올릴 수 있는 CSV 크기 (spring.servlet.multipart 한도보다 작게).</li>
 *   <li>maxRows: 머리글을 뺀 데이터 줄 수 상한 (빈 줄은 세지 않음).</li>
 *   <li>maxStudentsPerCourse: 강좌 한 줄의 student_external_ids 개수 상한.</li>
 *   <li>batchTtl: 미리보기를 반영(commit)할 수 있는 시간. 지나면 다시 올려야 하고, 정리 작업이 지운다.</li>
 *   <li>cleanupInterval: 만료된 미리보기를 지우는 작업 주기. @Scheduled 가 같은 키를 읽는다.</li>
 * </ul>
 */
@ConfigurationProperties("app.org.import")
public record OrgImportProperties(
        @DefaultValue("1MB") DataSize maxFileSize,
        @DefaultValue("1000") int maxRows,
        @DefaultValue("500") int maxStudentsPerCourse,
        @DefaultValue("1h") Duration batchTtl,
        @DefaultValue("10m") Duration cleanupInterval) {

    @ConstructorBinding
    public OrgImportProperties {
        if (maxFileSize == null || maxFileSize.toBytes() < 1) {
            throw new IllegalArgumentException("app.org.import.max-file-size 는 0보다 커야 해요");
        }
        if (maxRows < 1 || maxStudentsPerCourse < 1) {
            throw new IllegalArgumentException("app.org.import.max-rows · max-students-per-course 는 1 이상이어야 해요");
        }
        if (batchTtl == null || batchTtl.isZero() || batchTtl.isNegative()
                || cleanupInterval == null || cleanupInterval.isZero() || cleanupInterval.isNegative()) {
            throw new IllegalArgumentException("app.org.import.batch-ttl · cleanup-interval 은 0보다 커야 해요");
        }
    }

    public static OrgImportProperties defaults() {
        return new OrgImportProperties(DataSize.ofMegabytes(1), 1000, 500, Duration.ofHours(1),
                Duration.ofMinutes(10));
    }
}
