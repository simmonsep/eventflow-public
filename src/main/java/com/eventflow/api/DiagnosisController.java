package com.eventflow.api;

import com.eventflow.diagnosis.DiagnosisRepository;
import com.eventflow.diagnosis.DiagnosisService;
import com.eventflow.security.CallerContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Diagnosis endpoints.
 *
 * <p>Requesting one is admin-only because it is the only call in the system that can spend money —
 * the offline model costs nothing, but the interface has to be right for the day it is not. Reading
 * is open to any caller in the workspace: a viewer who can see a failure should be able to see the
 * explanation of it.</p>
 *
 * <p>The POST answers 202 with the queued run rather than waiting. The workbench then polls the run,
 * which is also what makes a slow model a progress bar instead of a hung request.</p>
 */
@RestController
@RequestMapping("/api")
public class DiagnosisController {

    private final DiagnosisService diagnoses;

    public DiagnosisController(DiagnosisService diagnoses) {
        this.diagnoses = diagnoses;
    }

    @PostMapping("/events/{eventId}/diagnoses")
    public ResponseEntity<Map<String, Object>> request(@PathVariable UUID eventId) {
        var caller = CallerContext.require().requireAdmin();
        DiagnosisRepository.RunRow run = diagnoses.request(eventId, caller);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", run.id());
        body.put("status", run.status());
        body.put("modelId", run.modelId());
        body.put("requestedAt", run.requestedAt());
        return ResponseEntity.accepted().body(body);
    }

    @GetMapping("/events/{eventId}/diagnoses")
    public List<DiagnosisRepository.RunRow> list(@PathVariable UUID eventId) {
        return diagnoses.list(eventId, CallerContext.require());
    }

    @GetMapping("/diagnoses/{id}")
    public DiagnosisRepository.DiagnosisView view(@PathVariable UUID id) {
        return diagnoses.view(id, CallerContext.require());
    }
}
