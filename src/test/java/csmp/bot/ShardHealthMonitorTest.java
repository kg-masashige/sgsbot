package csmp.bot;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import csmp.bot.monitor.ShardHealthMonitor;
import csmp.bot.monitor.ShardHealthMonitor.ShardState;
import csmp.bot.monitor.ShardMonitorSettings;

/**
 * シャード監視の判定ロジックのテスト.
 */
class ShardHealthMonitorTest {

	/** 手動で進める時計. */
	private static class MutableClock extends Clock {
		private Instant now = Instant.parse("2026-12-12T00:00:00Z");

		void advanceMinutes(long minutes) {
			now = now.plus(Duration.ofMinutes(minutes));
		}

		@Override
		public ZoneId getZone() {
			return ZoneId.of("UTC");
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	/** 状態を差し替えられるシャード. */
	private static class FakeShards implements ShardHealthMonitor.ShardAccess {
		final Map<Integer, ShardState> states = new HashMap<>();
		final List<Integer> restarted = new ArrayList<>();
		boolean failRestart = false;

		@Override
		public ShardState check(int shardId) {
			return states.getOrDefault(shardId, new ShardState(true, "CONNECTED"));
		}

		@Override
		public void restart(int shardId) {
			if (failRestart) {
				throw new IllegalStateException("restart failed");
			}
			restarted.add(shardId);
		}
	}

	private final MutableClock clock = new MutableClock();
	private final FakeShards shards = new FakeShards();
	/** すぐに送られた通知（緊急のみ）. */
	private final List<String> notices = new ArrayList<>();

	private ShardHealthMonitor createMonitor(boolean autoRestart) {
		// 判定10分、再起動間隔30分、3回再起動しても復旧しなければ緊急
		ShardMonitorSettings settings = new ShardMonitorSettings(Duration.ofMinutes(20), Duration.ofMinutes(5),
				Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofHours(24), autoRestart, 3, null);
		return new ShardHealthMonitor("shard 0-2", List.of(0, 1, 2), shards, notices::add, settings, clock);
	}

	@Test
	void 一時的な異常は再起動しない() {
		ShardHealthMonitor monitor = createMonitor(true);
		shards.states.put(1, new ShardState(false, "状態:WAITING_TO_RECONNECT"));
		monitor.check();
		clock.advanceMinutes(5);
		monitor.check();
		shards.states.remove(1);
		clock.advanceMinutes(5);
		monitor.check();

		assertTrue(shards.restarted.isEmpty());
		assertTrue(notices.isEmpty());
		assertTrue(monitor.createSummary().contains("異常検知 0件、再起動 0回"));
	}

	@Test
	void 再起動と復旧はすぐに通知せず集計に載せる() {
		ShardHealthMonitor monitor = createMonitor(true);
		shards.states.put(1, new ShardState(false, "未起動"));
		monitor.check();
		clock.advanceMinutes(10);
		monitor.check();
		assertEquals(List.of(1), shards.restarted);

		// 再起動間隔の間は再起動しない
		clock.advanceMinutes(5);
		monitor.check();
		assertEquals(1, shards.restarted.size());

		// 30分経っても異常なら再度再起動する
		clock.advanceMinutes(25);
		monitor.check();
		assertEquals(List.of(1, 1), shards.restarted);

		shards.states.remove(1);
		clock.advanceMinutes(5);
		monitor.check();

		assertTrue(notices.isEmpty(), "緊急でないものはすぐに通知しない");

		String summary = monitor.createSummary();
		assertTrue(summary.contains("異常検知 1件、再起動 2回、現在異常 0件"), summary);
		assertTrue(summary.contains("再起動: {1=2}"), summary);
		assertTrue(summary.contains("00:10 🔄 shard 1 を再起動しました"), summary);
		assertTrue(summary.contains("再起動2回目"), summary);
		assertTrue(summary.contains("✅ shard 1 が復旧しました。（異常の継続: 45分、再起動: 2回）"), summary);

		String next = monitor.createSummary();
		assertTrue(next.contains("異常検知 0件、再起動 0回"), "集計はリセットされる");
		assertFalse(next.contains("経過:"), next);
	}

	@Test
	void 再起動を繰り返しても復旧しなければ1回だけ緊急通知する() {
		ShardHealthMonitor monitor = createMonitor(true);
		shards.states.put(0, new ShardState(false, "状態:FAILED_TO_LOGIN"));
		monitor.check();
		for (int i = 0; i < 5; i++) {
			clock.advanceMinutes(i == 0 ? 10 : 30);
			monitor.check();
		}

		assertEquals(5, shards.restarted.size());
		assertEquals(1, notices.size());
		assertTrue(notices.get(0).startsWith("[shard 0-2] 🚨 shard 0 が3回再起動しても復旧しません。"), notices.get(0));
	}

	@Test
	void 再起動に失敗したらすぐに通知する() {
		ShardHealthMonitor monitor = createMonitor(true);
		shards.failRestart = true;
		shards.states.put(2, new ShardState(false, "未起動"));
		monitor.check();
		clock.advanceMinutes(10);
		monitor.check();

		assertEquals(1, notices.size());
		assertTrue(notices.get(0).contains("❌ shard 2 の再起動に失敗しました。IllegalStateException"), notices.get(0));
	}

	@Test
	void 自動再起動が無効なら検知を集計に1回だけ載せる() {
		ShardHealthMonitor monitor = createMonitor(false);
		shards.states.put(2, new ShardState(false, "ハートビート応答なし"));
		monitor.check();
		clock.advanceMinutes(10);
		monitor.check();
		clock.advanceMinutes(30);
		monitor.check();

		assertTrue(shards.restarted.isEmpty());
		assertTrue(notices.isEmpty());
		String summary = monitor.createSummary();
		assertTrue(summary.contains("現在異常 1件"), summary);
		assertEquals(1, summary.split("shard 2 の異常を検知しました", -1).length - 1, summary);
	}

	@Test
	void 環境変数から設定を作成する() {
		Map<String, String> env = Map.of(
				"SHARD_MONITOR_START_MINUTES", "1",
				"SHARD_MONITOR_AUTO_RESTART", "false",
				"SHARD_MONITOR_URGENT_RESTARTS", "5",
				"SHARD_MONITOR_WEBHOOK_URL", " https://example.invalid/hook ");
		ShardMonitorSettings settings = ShardMonitorSettings.fromEnv(env::get);
		assertEquals(Duration.ofMinutes(1), settings.startDelay());
		assertEquals(Duration.ofMinutes(5), settings.interval());
		assertEquals(Duration.ofMinutes(10), settings.threshold());
		assertEquals(Duration.ofMinutes(30), settings.restartCooldown());
		assertEquals(Duration.ofHours(24), settings.summaryInterval());
		assertFalse(settings.autoRestart());
		assertEquals(5, settings.urgentRestartCount());
		assertEquals("https://example.invalid/hook", settings.webhookUrl());
		assertFalse(settings.toString().contains("example.invalid"), "URLはログに出さない");

		assertTrue(ShardMonitorSettings.fromEnv(key -> null).autoRestart());
		assertEquals(3, ShardMonitorSettings.fromEnv(key -> null).urgentRestartCount());
	}
}
