package com.eventflow.ingress;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.HttpHeaders;

/**
 * The single ingest endpoint.
 *
 * <p>The body is taken as raw bytes: the signature is over the bytes that arrived, so the request
 * must never be re-serialised before verification.</p>
 */
@RestController
@RequestMapping("/api/v1/ingest")
public class IngressController {

    private final IngestService ingestService;

    public IngressController(IngestService ingestService) {
        this.ingestService = ingestService;
    }

    @PostMapping("/{sourceKey}")
    public ResponseEntity<IngestResponse> ingest(@PathVariable String sourceKey,
                                                 @RequestBody(required = false) byte[] body,
                                                 @RequestHeader HttpHeaders headers) {
        IngestResult result = ingestService.accept(sourceKey, body, headers);
        HttpStatus status = result.status() == IngestStatus.ACCEPTED
                ? HttpStatus.ACCEPTED
                : HttpStatus.OK;
        return ResponseEntity.status(status)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(IngestResponse.from(result));
    }
}
