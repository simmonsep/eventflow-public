package com.eventflow.ingress;

import com.eventflow.source.SourceAdapter;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Adapter to verifier lookup. Adding a dialect means adding one bean, not editing the service. */
@Component
public class SignatureVerifiers {

    private final Map<SourceAdapter, WebhookSignatureVerifier> byAdapter = new EnumMap<>(SourceAdapter.class);

    public SignatureVerifiers(List<WebhookSignatureVerifier> verifiers) {
        for (WebhookSignatureVerifier verifier : verifiers) {
            WebhookSignatureVerifier previous = byAdapter.put(verifier.adapter(), verifier);
            if (previous != null) {
                throw new IllegalStateException("Two verifiers registered for " + verifier.adapter());
            }
        }
    }

    public WebhookSignatureVerifier forAdapter(SourceAdapter adapter) {
        WebhookSignatureVerifier verifier = byAdapter.get(adapter);
        if (verifier == null) {
            throw new IllegalStateException("No signature verifier registered for adapter " + adapter);
        }
        return verifier;
    }
}
