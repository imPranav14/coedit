package io.github.impranav14.collab.presence;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.impranav14.collab.IntegrationTest;
import io.github.impranav14.collab.presence.PresenceMessages.Anchor;
import io.github.impranav14.collab.presence.PresenceMessages.Bias;
import io.github.impranav14.collab.presence.PresenceMessages.StoredPresence;
import io.github.impranav14.collab.presence.PresenceStore.PutResult;
import io.github.impranav14.collab.presence.PresenceStore.Reaped;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The four Lua scripts against a real Redis (Testcontainers, the Compose image). Expiry is
 * simulated by setting a lease's score to 0 (long past) rather than by waiting, so nothing here
 * depends on timing.
 */
@IntegrationTest
class PresenceStoreTests {

	private static final Duration LEASE = Duration.ofSeconds(30);

	@Autowired
	private PresenceStore store;

	@Autowired
	private StringRedisTemplate redis;

	private UUID doc;

	@BeforeEach
	void clean() {
		Set<String> keys = redis.keys("presence:*");
		if (!keys.isEmpty()) {
			redis.delete(keys);
		}
		doc = UUID.randomUUID();
	}

	private static StoredPresence state(String replica, String session, long version) {
		return new StoredPresence(replica, session, "instance", version, "name-" + version, new Anchor(null, Bias.AFTER), null);
	}

	private String member(String replica) {
		return PresenceStore.leaseMember(doc, replica);
	}

	private void expire(String replica) {
		redis.opsForZSet().add(PresenceStore.LEASES, member(replica), 0);
	}

	private long redisNowMillis() {
		return redis.execute((RedisCallback<Long>) RedisServerCommands::time);
	}

	@Test
	void putStoresTheStateAndALeaseOnRedisClock() {
		long before = redisNowMillis();
		assertThat(store.put(doc, state("a", "s1", 1), LEASE)).isEqualTo(PutResult.NEW);
		long after = redisNowMillis();

		Double expiry = redis.opsForZSet().score(PresenceStore.LEASES, member("a"));
		assertThat(expiry.longValue()).isBetween(before + LEASE.toMillis(), after + LEASE.toMillis());
		assertThat(store.participants(doc)).containsExactly(state("a", "s1", 1));
		// The safety net: the document's hash expires by itself after 2 x lease without puts.
		assertThat(redis.getExpire(PresenceStore.stateKey(doc))).isBetween(LEASE.toSeconds() + 1, 2 * LEASE.toSeconds());
	}

	@Test
	void aLowerVersionNeverOverwritesAHigherOne() {
		store.put(doc, state("a", "s1", 5), LEASE);
		assertThat(store.put(doc, state("a", "s1", 4), LEASE)).isEqualTo(PutResult.STALE);
		assertThat(store.participants(doc)).containsExactly(state("a", "s1", 5));

		assertThat(store.put(doc, state("a", "s1", 5), LEASE)).as("a renewal: same version").isEqualTo(PutResult.REPLACED);
		assertThat(store.put(doc, state("a", "s2", 6), LEASE)).isEqualTo(PutResult.REPLACED);
		assertThat(store.participants(doc)).containsExactly(state("a", "s2", 6));
	}

	@Test
	void removeOnlyDeletesTheEntryOfTheSameSession() {
		store.put(doc, state("a", "new-session", 2), LEASE);
		assertThat(store.remove(doc, "a", "old-session")).as("a superseded session's late disconnect").isFalse();
		assertThat(store.participants(doc)).hasSize(1);

		assertThat(store.remove(doc, "a", "new-session")).isTrue();
		assertThat(store.participants(doc)).isEmpty();
		assertThat(redis.opsForZSet().score(PresenceStore.LEASES, member("a"))).isNull();
	}

	@Test
	void removeDropsAnOrphanedLease() {
		redis.opsForZSet().add(PresenceStore.LEASES, member("ghost"), Double.MAX_VALUE);
		assertThat(store.remove(doc, "ghost", "any")).isFalse();
		assertThat(redis.opsForZSet().score(PresenceStore.LEASES, member("ghost"))).isNull();
	}

	@Test
	void reapRemovesExactlyTheExpiredAndReturnsTheirLastState() {
		store.put(doc, state("gone", "s1", 3), LEASE);
		store.put(doc, state("here", "s2", 1), LEASE);
		expire("gone");

		List<Reaped> reaped = store.reap(100);

		assertThat(reaped).containsExactly(new Reaped(doc, "gone", state("gone", "s1", 3)));
		assertThat(store.participants(doc)).containsExactly(state("here", "s2", 1));
		assertThat(redis.opsForHash().hasKey(PresenceStore.stateKey(doc), "gone")).isFalse();
		assertThat(redis.opsForZSet().score(PresenceStore.LEASES, member("gone"))).isNull();
		assertThat(store.reap(100)).isEmpty();
	}

	@Test
	void aRenewalAfterExpiryButBeforeTheReaperSavesTheParticipant() {
		// The race the atomic script exists for: the lease is past, the owner renews, then the reaper runs.
		store.put(doc, state("a", "s1", 1), LEASE);
		expire("a");
		store.put(doc, state("a", "s1", 1), LEASE);

		assertThat(store.reap(100)).isEmpty();
		assertThat(store.participants(doc)).hasSize(1);
	}

	@Test
	void reapReportsALeaseWhoseStateHadAlreadyGone() {
		store.put(doc, state("a", "s1", 1), LEASE);
		redis.opsForHash().delete(PresenceStore.stateKey(doc), "a");
		expire("a");
		assertThat(store.reap(100)).containsExactly(new Reaped(doc, "a", null));
	}

	@Test
	void reapTakesAtMostTheLimitPerCall() {
		for (int i = 0; i < 150; i++) {
			store.put(doc, state("r" + i, "s", 1), LEASE);
			expire("r" + i);
		}
		assertThat(store.reap(100)).hasSize(100);
		assertThat(store.reap(100)).hasSize(50);
		assertThat(store.participants(doc)).isEmpty();
	}

	@Test
	void aMalformedLeaseMemberIsRemovedAndSkipped() {
		redis.opsForZSet().add(PresenceStore.LEASES, "not-a-uuid:x", 0);
		assertThat(store.reap(100)).isEmpty();
		assertThat(redis.opsForZSet().size(PresenceStore.LEASES)).isZero();
	}

	@Test
	void theSnapshotLeavesOutExpiredButUnreapedEntriesAndOtherDocuments() {
		store.put(doc, state("live", "s1", 1), LEASE);
		store.put(doc, state("expired", "s2", 1), LEASE);
		expire("expired");
		store.put(UUID.randomUUID(), state("elsewhere", "s3", 1), LEASE);

		assertThat(store.participants(doc)).extracting(StoredPresence::replicaId).containsExactly("live");
	}

	@Test
	void anUnreadableStoredStateIsSkippedNotFatal() {
		store.put(doc, state("ok", "s1", 1), LEASE);
		redis.opsForHash().put(PresenceStore.stateKey(doc), "bad", "{not json");
		redis.opsForZSet().add(PresenceStore.LEASES, member("bad"), Double.MAX_VALUE);
		assertThat(store.participants(doc)).extracting(StoredPresence::replicaId).containsExactly("ok");
	}
}
