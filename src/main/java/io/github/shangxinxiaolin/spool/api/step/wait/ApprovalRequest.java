package io.github.shangxinxiaolin.spool.api.step.wait;

import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalOutcome;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * What an {@code approval} step shows to a human. The decision is recorded once, together with the
 * actor and the reason, and cannot be changed afterwards. When {@code timeout} expires the step
 * returns {@link ApprovalOutcome#EXPIRED}.
 */
public record ApprovalRequest(
        String title,
        String summary,
        String payload,
        Duration timeout,
        List<String> approvers) {

    public ApprovalRequest {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title is required");
        }
        summary = summary == null ? "" : summary;
        payload = payload == null ? "null" : payload;
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("approval timeout must be positive");
        }
        approvers = approvers == null ? List.of() : List.copyOf(approvers);
    }

    public static ApprovalRequest of(String title, String summary, String payload) {
        return new ApprovalRequest(title, summary, payload, null, List.of());
    }

    /** Builder for {@link ApprovalRequest}. */
    public static final class Builder {

        private final String title;
        private String summary = "";
        private String payload = "null";
        private Duration timeout;
        private List<String> approvers = List.of();

        private Builder(String title) {
            this.title = Objects.requireNonNull(title);
        }

        public Builder summary(String summary) {
            this.summary = Objects.requireNonNull(summary);
            return this;
        }

        public Builder payload(String payload) {
            this.payload = Objects.requireNonNull(payload);
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout);
            return this;
        }

        public Builder approvers(String... approvers) {
            this.approvers = List.of(approvers);
            return this;
        }

        public ApprovalRequest build() {
            return new ApprovalRequest(title, summary, payload, timeout, approvers);
        }
    }
}
