package com.eventflow.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * One response from the model, after parsing.
 *
 * <p>The contract is deliberately small: a model may either ask for a tool or answer. It may not do
 * both in one turn, and it may not do anything else. That is what keeps the loop in
 * {@link DiagnosisRunner} finite — every turn either spends one unit of tool budget or ends the run,
 * so there is no state in which the model can keep talking without progress.</p>
 */
public sealed interface ModelTurn permits ModelTurn.ToolCall, ModelTurn.Answer {

    record ToolCall(String tool, JsonNode args) implements ModelTurn {
    }

    record Answer(List<RawFinding> findings) implements ModelTurn {
    }

    record RawFinding(FindingKind kind, String text, List<RawEvidence> evidence) {
    }

    /** @param label human-readable, optional; the id alone is what the validator checks */
    record RawEvidence(EvidenceKind kind, String ref, String label) {
    }
}
