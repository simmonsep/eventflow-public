package com.eventflow.diagnosis;

import com.eventflow.common.NotFoundException;
import com.eventflow.security.Caller;
import com.eventflow.workbench.EventQueryRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The workbench-facing side of diagnosis: request one, list them, read one.
 *
 * <p>Everything here is scoped by the caller's workspace and, for a request, by the event actually
 * being in it — so asking for a diagnosis of another workspace's event answers 404, exactly like
 * opening that event does.</p>
 */
@Service
public class DiagnosisService {

    private final DiagnosisRepository runs;
    private final EventQueryRepository events;
    private final DiagnosisModel model;

    public DiagnosisService(DiagnosisRepository runs, EventQueryRepository events, DiagnosisModel model) {
        this.runs = runs;
        this.events = events;
        this.model = model;
    }

    /**
     * Queues a diagnosis and returns the run to watch.
     *
     * <p>If one is already queued or running for the same event, that one is returned instead of
     * creating a second — the button is idempotent while it is in flight, which is the behaviour a
     * person clicking twice expects.</p>
     *
     * @throws NotFoundException when the event is not in the caller's workspace
     */
    public DiagnosisRepository.RunRow request(UUID eventId, Caller caller) {
        events.requireDetail(eventId, caller.workspaceId());
        return runs.inFlight(eventId, caller.workspaceId())
                .orElseGet(() -> {
                    UUID id = UUID.randomUUID();
                    runs.insertQueued(id, caller.workspaceId(), eventId, caller.subject(),
                            model.id(), DiagnosisPrompt.VERSION);
                    return runs.run(id).orElseThrow();
                });
    }

    public List<DiagnosisRepository.RunRow> list(UUID eventId, Caller caller) {
        events.requireDetail(eventId, caller.workspaceId());
        return runs.listByEvent(eventId, caller.workspaceId());
    }

    public DiagnosisRepository.DiagnosisView view(UUID runId, Caller caller) {
        return runs.view(runId, caller.workspaceId())
                .orElseThrow(() -> new NotFoundException("diagnosis " + runId + " not found"));
    }
}
