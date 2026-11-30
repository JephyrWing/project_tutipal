package com.my.tutipal_back.org;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.my.tutipal_back.org.OrgImportDtos.CommitResult;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatch;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatchSummary;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;

/**
 * PT-136 기관 명단 · 강좌 CSV 가져오기. 로그인은 필터가, 기관 관리자 권한은 OrgImportService 의 OrgAccess 가 확인한다
 * (남의 기관 → 403).
 */
@RestController
@RequestMapping("/api/orgs/{orgId}/admin/imports")
class OrgImportController {

    private final OrgImportService service;

    OrgImportController(OrgImportService service) {
        this.service = service;
    }

    /** multipart/form-data: file (CSV), kind (MEMBERS | COURSES, 쿼리 또는 폼 칸). 미리보기만 만든다. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ImportBatch upload(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                              @RequestParam ImportKind kind, @RequestParam("file") MultipartFile file) {
        return service.upload(userId(me), orgId, kind, file);
    }

    @GetMapping
    public List<ImportBatchSummary> recent(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId) {
        return service.recent(userId(me), orgId);
    }

    /** 빈 양식 CSV (UTF-8 BOM + 머리글). */
    @GetMapping("/template")
    public ResponseEntity<byte[]> template(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                           @RequestParam ImportKind kind) {
        byte[] body = service.template(userId(me), orgId, kind).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("tutipal-" + kind.name().toLowerCase(Locale.ROOT) + "-template.csv").build()
                        .toString())
                .body(body);
    }

    @GetMapping("/{batchId}")
    public ImportBatch get(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                           @PathVariable long batchId) {
        return service.get(userId(me), orgId, batchId);
    }

    /** 오류 줄이 없을 때 한 번만 반영. 새 연결 코드는 이 응답에서만 보인다. */
    @PostMapping("/{batchId}/commit")
    public CommitResult commit(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                               @PathVariable long batchId) {
        return service.commit(userId(me), orgId, batchId);
    }

    private static long userId(OAuth2User me) {
        return Long.parseLong(me.getName());
    }
}
