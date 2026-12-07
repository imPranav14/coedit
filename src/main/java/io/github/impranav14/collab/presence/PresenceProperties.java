package io.github.impranav14.collab.presence;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Presence timings (D-061), bound from {@code collab.presence.*} in {@code application.properties}.
 * Boot turns {@code 30s} into a {@link Duration}. Tests shorten them to see expiry quickly.
 *
 * @param lease         how long a participant stays present without a renewal
 * @param renewInterval how often this instance renews the leases of its open sessions
 * @param reapInterval  how often expired leases are removed and announced as "left"
 */
@ConfigurationProperties("collab.presence")
record PresenceProperties(Duration lease, Duration renewInterval, Duration reapInterval) {

	PresenceProperties {
		Objects.requireNonNull(lease, "collab.presence.lease");
		Objects.requireNonNull(renewInterval, "collab.presence.renew-interval");
		Objects.requireNonNull(reapInterval, "collab.presence.reap-interval");
		// At least two renewals per lease, so one slow or failed renewal doesn't make a live user vanish.
		if (renewInterval.multipliedBy(2).compareTo(lease) > 0) {
			throw new IllegalArgumentException("collab.presence.renew-interval must be at most half of collab.presence.lease");
		}
	}
}
