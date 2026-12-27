package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.sync.application.NotionFingerprintService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Manual trigger of {@link NotionFingerprintService}. Internal operations endpoint, same trust model as
 * the backfill. Reports without storing anything unless {@code apply=true}.
 */
@RestController
@ConditionalOnProperty(name = "app.features.sync.notion-fingerprint-tool.enabled", havingValue = "true")
class NotionFingerprintController {

    private final NotionFingerprintService service;

    NotionFingerprintController(NotionFingerprintService service) {
        this.service = service;
    }

    @PostMapping("/internal/notion/fingerprints")
    NotionFingerprintService.Report fingerprint(@RequestParam(defaultValue = "false") boolean apply) {
        return service.fingerprint(apply);
    }
}
