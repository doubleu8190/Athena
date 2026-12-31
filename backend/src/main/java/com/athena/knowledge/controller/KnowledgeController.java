package com.athena.knowledge.controller;

import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBasePatchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentPatchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchHit;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeTextRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionChunkListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.service.KnowledgeDocumentService;
import com.athena.knowledge.service.KnowledgeDocumentService.DownloadedSource;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.web.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.config.properties.KnowledgeWorkerProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.multipart.MultipartFile;
import com.athena.knowledge.model.KnowledgeModels;

/**
 * 知识库目录、文档管理与混合检索 HTTP REST 接口（挂载于 /api/v1/knowledge-bases，共 18 个端点）。
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases")
@Validated
public class KnowledgeController {

        private final KnowledgeService knowledgeService;
        private final KnowledgeDocumentService documentService;
        private final KnowledgeSearchService searchService;
        private final KnowledgeWorkerProperties workerProperties;

        @Autowired
        public KnowledgeController(
                        KnowledgeService knowledgeService,
                        KnowledgeDocumentService documentService,
                        KnowledgeSearchService searchService,
                        KnowledgeWorkerProperties workerProperties) {
                this.knowledgeService = knowledgeService;
                this.documentService = documentService;
                this.searchService = searchService;
                this.workerProperties = workerProperties;
        }

        /**
         * 1. 创建知识库。
         */
        @PostMapping
        public ResponseEntity<KnowledgeBaseResponse> createBase(
                        @Valid @RequestBody KnowledgeBaseRequest body, HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                KnowledgeBaseResponse created = knowledgeService.createBase(auth.user().id(), body);
                return ResponseEntity.status(HttpStatus.CREATED).body(created);
        }

        /**
         * 2. 分页列出当前用户可读知识库。
         */
        @GetMapping
        public KnowledgeBaseListResponse listBases(
                        @RequestParam(defaultValue = "1") @Min(1) int page,
                        @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
                        @RequestParam(name = "visibility_scope", required = false) String visibilityScope,
                        @RequestParam(name = "owner_department_id", required = false) @Size(min = 1, max = 64) String ownerDepartmentId,
                        @RequestParam(name = "include_manageable", defaultValue = "false") boolean includeManageable,
                        @RequestParam(name = "q", required = false) @Size(max = 200) String q,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return knowledgeService.listBases(
                                auth.user().id(), page, pageSize, visibilityScope, ownerDepartmentId, includeManageable, q);
        }

        /**
         * 3. 读取单个知识库详情。
         */
        @GetMapping("/{base_id}")
        public KnowledgeBaseResponse getBase(
                        @PathVariable("base_id") String baseId, HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return knowledgeService.getBase(auth.user().id(), baseId);
        }

        /**
         * 4. 更新知识库名称、描述或可见性配置。
         */
        @PatchMapping("/{base_id}")
        public KnowledgeBaseResponse patchBase(
                        @PathVariable("base_id") String baseId,
                        @Valid @RequestBody KnowledgeBasePatchRequest body,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return knowledgeService.updateBase(auth.user().id(), baseId, body);
        }

        /**
         * 5. 软删除知识库。
         */
        @DeleteMapping("/{base_id}")
        public ResponseEntity<Void> deleteBase(
                        @PathVariable("base_id") String baseId, HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                knowledgeService.deleteBase(auth.user().id(), baseId);
                return ResponseEntity.noContent().build();
        }

        /**
         * 6. 幂等导入文本文档。
         */
        @PostMapping("/{base_id}/documents/text")
        public ResponseEntity<KnowledgeImportResponse> createTextDocument(
                        @PathVariable("base_id") String baseId,
                        @Valid @RequestBody KnowledgeTextRequest body,
                        @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 1, max = 128) String idempotencyKey,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                KnowledgeImportResponse res = documentService.createTextDocument(
                                auth.user().id(), baseId, body.title(), body.text(), idempotencyKey);
                return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
        }

        /**
         * 7. 幂等上传文件创建文档。
         */
        @PostMapping(value = "/{base_id}/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        public ResponseEntity<KnowledgeImportResponse> uploadDocument(
                        @PathVariable("base_id") String baseId,
                        @RequestParam("title") @NotBlank @Size(min = 1, max = 255) String title,
                        @RequestParam("file") MultipartFile file,
                        @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 1, max = 128) String idempotencyKey,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                byte[] content = readBoundedUpload(file);
                String filename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "";
                KnowledgeImportResponse res = documentService.createFileDocument(
                                auth.user().id(), baseId, title, filename, content, idempotencyKey);
                return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
        }

        /**
         * 8. 幂等上传文件替换文档新版本。
         */
        @PostMapping(value = "/{base_id}/documents/{document_id}/versions/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        public ResponseEntity<KnowledgeImportResponse> replaceUpload(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        @RequestParam("file") MultipartFile file,
                        @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 1, max = 128) String idempotencyKey,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                byte[] content = readBoundedUpload(file);
                String filename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "";
                KnowledgeImportResponse res = documentService.replaceFileDocument(
                                auth.user().id(), baseId, documentId, filename, content, idempotencyKey);
                return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
        }

        /**
         * 9. 幂等替换文档文本新版本。
         */
        @PostMapping("/{base_id}/documents/{document_id}/versions/text")
        public ResponseEntity<KnowledgeImportResponse> replaceText(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        @Valid @RequestBody KnowledgeTextRequest body,
                        @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 1, max = 128) String idempotencyKey,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                KnowledgeImportResponse res = documentService.replaceTextDocument(
                                auth.user().id(), baseId, documentId, body.text(), idempotencyKey);
                return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
        }

        /**
         * 10. 分页列出知识库文档。
         */
        @GetMapping("/{base_id}/documents")
        public KnowledgeDocumentListResponse listDocuments(
                        @PathVariable("base_id") String baseId,
                        @RequestParam(defaultValue = "1") @Min(1) int page,
                        @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
                        @RequestParam(name = "q", required = false) @Size(max = 200) String q,
                        @RequestParam(name = "status", required = false) @Size(max = 32) String status,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return documentService.listDocuments(auth.user().id(), baseId, page, pageSize, q, status);
        }

        /**
         * 11. 读取单个文档详情。
         */
        @GetMapping("/{base_id}/documents/{document_id}")
        public KnowledgeDocumentResponse getDocument(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return documentService.getDocument(auth.user().id(), baseId, documentId);
        }

        /**
         * 12. 列出文档全部历史版本。
         */
        @GetMapping("/{base_id}/documents/{document_id}/versions")
        public List<KnowledgeVersionResponse> listVersions(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return documentService.listVersions(auth.user().id(), baseId, documentId);
        }

        /**
         * 13. 重试失败的文档版本。
         */
        @PostMapping("/{base_id}/documents/{document_id}/versions/{version_id}/retry")
        public ResponseEntity<KnowledgeVersionResponse> retryVersion(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        @PathVariable("version_id") String versionId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                KnowledgeVersionResponse res = documentService.retryVersion(auth.user().id(), baseId, documentId,
                                versionId);
                return ResponseEntity.status(HttpStatus.ACCEPTED).body(res);
        }

        /**
         * 14. 更新文档标题。
         */
        @PatchMapping("/{base_id}/documents/{document_id}")
        public KnowledgeDocumentResponse patchDocument(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        @Valid @RequestBody KnowledgeDocumentPatchRequest body,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return documentService.renameDocument(auth.user().id(), baseId, documentId, body.title());
        }

        /**
         * 15. 软删除文档。
         */
        @DeleteMapping("/{base_id}/documents/{document_id}")
        public ResponseEntity<Void> deleteDocument(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                documentService.deleteDocument(auth.user().id(), baseId, documentId);
                return ResponseEntity.noContent().build();
        }

        /**
         * 16. 单库混合检索。
         */
        @PostMapping("/{base_id}/search")
        public KnowledgeSearchResponse search(
                        @PathVariable("base_id") String baseId,
                        @Valid @RequestBody KnowledgeSearchRequest body,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                SearchResult result = searchService.search(
                                auth.user().id(),
                                List.of(baseId),
                                body.query(),
                                body.resolvedLimit(),
                                workerProperties.defaultContextBudget(),
                                false);
                return new KnowledgeSearchResponse(
                                result.hits().stream().map(KnowledgeSearchHit::fromDomain).toList(),
                                result.channels(),
                                result.degradedReasons());
        }

        /**
         * 17. 下载指定历史版本原文或原件二进制内容。
         */
        @GetMapping("/{base_id}/documents/{document_id}/versions/{version_id}/source")
        public ResponseEntity<byte[]> downloadSource(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        @PathVariable("version_id") String versionId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                DownloadedSource src = documentService.downloadSource(auth.user().id(), baseId, documentId, versionId);
                String encodedName = URLEncoder.encode(src.filename(), StandardCharsets.UTF_8).replace("+", "%20");
                return ResponseEntity.ok()
                                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedName)
                                .header("X-Content-Type-Options", "nosniff")
                                .contentType(MediaType.parseMediaType(src.mediaType()))
                                .body(src.content());
        }

        /**
         * 18. 读取单个知识片段详情。
         */
        @GetMapping("/{base_id}/chunks/{chunk_id}")
        public KnowledgeSearchHit getChunk(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("chunk_id") String chunkId,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return searchService.getChunk(auth.user().id(), baseId, chunkId);
        }

        /**
         * 19. 分页列出指定文档版本的检索分片。
         */
        @GetMapping("/{base_id}/documents/{document_id}/versions/{version_id}/chunks")
        public KnowledgeVersionChunkListResponse listVersionChunks(
                        @PathVariable("base_id") String baseId,
                        @PathVariable("document_id") String documentId,
                        @PathVariable("version_id") String versionId,
                        @RequestParam(defaultValue = "1") @Min(1) int page,
                        @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
                        HttpServletRequest request) {
                AuthContext auth = AuthPrecheckFilter.requireAuth(request);
                return documentService.listVersionChunks(
                                auth.user().id(), baseId, documentId, versionId, page, pageSize);
        }

        private static byte[] readBoundedUpload(MultipartFile file) {
                if (file == null || file.isEmpty()) {
                        throw new DomainException(
                                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_size_invalid");
                }
                if (file.getSize() > KnowledgeModels.MAX_ORIGINAL_BYTES) {
                        throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "document_file_too_large");
                }
                try {
                        byte[] bytes = file.getBytes();
                        if (bytes.length > KnowledgeModels.MAX_ORIGINAL_BYTES) {
                                throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "document_file_too_large");
                        }
                        return bytes;
                } catch (IOException e) {
                        throw new DomainException(
                                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_size_invalid");
                }
        }
}
