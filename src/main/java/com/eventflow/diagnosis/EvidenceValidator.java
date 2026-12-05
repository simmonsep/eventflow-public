package com.eventflow.diagnosis;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Checks every citation against the facts that were gathered for this run.
 *
 * <p>This is the mechanism that stops a model from inventing a delivery, citing a plausible-looking
 * uuid, or attaching a confident sentence to nothing. The check is deliberately against the
 * <em>stored facts</em> rather than against the database: the facts were read inside the caller's
 * workspace moments earlier, so a citation that resolves here cannot be a row from somewhere else,
 * and re-querying would only add a way for the report and its evidence to disagree.</p>
 *
 * <p>One bad citation fails the whole answer. Dropping just that finding would leave a report that
 * looks complete and quietly lost the part the model was least sure of.</p>
 */
@Component
public class EvidenceValidator {

    /** The keys a {@code METRIC} citation may name, all of which the aggregate actually holds. */
    static final List<String> METRIC_KEYS = List.of(
            "deliveries", "succeeded", "failed", "pending", "success_rate", "attempts",
            "latency_p50_ms", "latency_max_ms", "failure_classes", "routed");

    public List<DiagnosisRepository.PersistedFinding> validate(ModelTurn.Answer answer,
                                                               DiagnosisFacts facts) {
        Set<String> resolvable = resolvableRefs(facts);
        List<String> problems = new ArrayList<>();
        List<DiagnosisRepository.PersistedFinding> findings = new ArrayList<>(answer.findings().size());

        for (ModelTurn.RawFinding finding : answer.findings()) {
            List<DiagnosisRepository.EvidenceRow> kept = new ArrayList<>();
            for (ModelTurn.RawEvidence cite : finding.evidence()) {
                String key = cite.kind().name() + ":" + cite.ref();
                if (!resolvable.contains(key)) {
                    problems.add(finding.kind() + " cites " + key + " which is not in the facts");
                    continue;
                }
                kept.add(new DiagnosisRepository.EvidenceRow(cite.kind().name(), cite.ref(),
                        cite.label()));
            }
            if (kept.isEmpty()) {
                // Every citation on this finding was bad; the sentence stands on nothing.
                continue;
            }
            findings.add(new DiagnosisRepository.PersistedFinding(finding.kind().name(),
                    finding.text(), List.copyOf(kept)));
        }

        if (!problems.isEmpty()) {
            throw new InvalidEvidenceException(String.join("; ", problems));
        }
        if (findings.isEmpty()) {
            throw new InvalidEvidenceException("answer contains no citable finding");
        }
        return findings;
    }

    private Set<String> resolvableRefs(DiagnosisFacts facts) {
        Set<String> refs = new HashSet<>();
        refs.add(key(EvidenceKind.EVENT, facts.eventId().toString()));
        if (facts.routing() != null) {
            // A routing run is keyed by its event: the table's primary key is the event id, so
            // citing the run means citing the event it belongs to.
            refs.add(key(EvidenceKind.ROUTING_RUN, facts.eventId().toString()));
        }
        for (DiagnosisFacts.DecisionFact decision : facts.decisions()) {
            refs.add(key(EvidenceKind.DECISION, decision.id().toString()));
        }
        for (DiagnosisFacts.DeliveryFact delivery : facts.deliveries()) {
            refs.add(key(EvidenceKind.DELIVERY, delivery.id().toString()));
            for (DiagnosisFacts.AttemptFact attempt : delivery.attemptLog()) {
                refs.add(key(EvidenceKind.ATTEMPT, attempt.id().toString()));
            }
        }
        for (String metric : METRIC_KEYS) {
            refs.add(key(EvidenceKind.METRIC, metric));
        }
        return refs;
    }

    /** Counts per kind, for the run summary and the tests. */
    public static Map<String, Integer> histogram(List<DiagnosisRepository.PersistedFinding> findings) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (DiagnosisRepository.PersistedFinding finding : findings) {
            counts.merge(finding.kind(), 1, Integer::sum);
        }
        return counts;
    }

    private static String key(EvidenceKind kind, String ref) {
        return kind.name() + ":" + ref;
    }

    /** Convenience for callers that only have a string id; keeps the key format in one place. */
    static String key(EvidenceKind kind, UUID ref) {
        return key(kind, ref.toString());
    }
}
