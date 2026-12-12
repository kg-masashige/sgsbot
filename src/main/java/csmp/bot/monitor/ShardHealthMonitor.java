package csmp.bot.monitor;

import java.lang.invoke.MethodHandles;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * シャード単位の稼働監視.
 * 定期的に担当シャードの状態を確認し、異常が一定時間続いたシャードを再起動する。
 * 再起動の失敗や、再起動を繰り返しても復旧しない場合は緊急としてすぐに通知する。
 * それ以外の検知・再起動・復旧は、一定時間ごと（既定は1日1回）の集計でまとめて通知する。
 */
public class ShardHealthMonitor {

	/**
	 * シャードの状態.
	 * @param healthy 正常ならtrue
	 * @param description 状態の説明
	 */
	public record ShardState(boolean healthy, String description) {
	}

	/**
	 * シャードの状態取得と再起動の窓口.
	 */
	public interface ShardAccess {
		/**
		 * @param shardId シャードID
		 * @return シャードの状態
		 */
		ShardState check(int shardId);

		/**
		 * シャードを再起動する（未起動の場合は起動する）.
		 * @param shardId シャードID
		 */
		void restart(int shardId);
	}

	/**
	 * 異常が続いているシャードの記録.
	 */
	private static class Incident {
		private final Instant since;
		private String description;
		private boolean reported = false;
		private Instant lastRestart = null;
		private int restartCount = 0;

		private Incident(Instant since, String description) {
			this.since = since;
			this.description = description;
		}
	}

	private static Logger logger = LogManager.getLogger(MethodHandles.lookup().lookupClass());

	private final String label;
	private final List<Integer> shardIds;
	private final ShardAccess access;
	private final Consumer<String> notifier;
	private final ShardMonitorSettings settings;
	private final Clock clock;

	/** シャードID → 継続中の異常. */
	private final Map<Integer, Incident> incidents = new HashMap<>();
	/** 集計期間中の異常検知件数（シャードID → 件数）. */
	private final Map<Integer, Integer> detectCounts = new TreeMap<>();
	/** 集計期間中の再起動回数（シャードID → 回数）. */
	private final Map<Integer, Integer> restartCounts = new TreeMap<>();
	/** 集計期間中の出来事（時刻付き）. */
	private final List<String> events = new ArrayList<>();
	/** 集計通知に載せる出来事の上限（Discordの文字数制限のため）. */
	private static final int MAX_SUMMARY_EVENTS = 15;
	private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("MM/dd HH:mm");
	/** 集計期間の開始時刻. */
	private Instant summaryStart;

	/**
	 * コンストラクタ.
	 * @param label 通知に付ける識別名（例: shard 0-29）
	 * @param shardIds 監視するシャードID
	 * @param access シャードの状態取得・再起動
	 * @param notifier 通知先
	 * @param settings 設定
	 * @param clock 時計
	 */
	public ShardHealthMonitor(String label, List<Integer> shardIds, ShardAccess access,
			Consumer<String> notifier, ShardMonitorSettings settings, Clock clock) {
		this.label = label;
		this.shardIds = List.copyOf(shardIds);
		this.access = access;
		this.notifier = notifier;
		this.settings = settings;
		this.clock = clock;
		this.summaryStart = clock.instant();
	}

	/**
	 * 定期実行を開始する.
	 */
	public void start() {
		ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread thread = new Thread(r, "shard-health-monitor");
			thread.setDaemon(true);
			return thread;
		});
		long startMinutes = settings.startDelay().toMinutes();
		scheduler.scheduleWithFixedDelay(this::checkSafely,
				startMinutes, settings.interval().toMinutes(), TimeUnit.MINUTES);
		long summaryMinutes = settings.summaryInterval().toMinutes();
		scheduler.scheduleAtFixedRate(this::summarySafely,
				startMinutes + summaryMinutes, summaryMinutes, TimeUnit.MINUTES);

		logger.info("シャード監視を開始します。" + label + " 対象:" + shardIds.size() + "件 " + settings);
	}

	private void checkSafely() {
		try {
			check();
		} catch (Throwable e) {
			logger.error("シャード監視でエラーが発生しました。", e);
		}
	}

	private void summarySafely() {
		try {
			String summary = createSummary();
			logger.info(summary);
			notifier.accept(summary);
		} catch (Throwable e) {
			logger.error("シャード監視の集計でエラーが発生しました。", e);
		}
	}

	/**
	 * 全シャードの状態を確認し、必要に応じて通知・再起動する.
	 */
	public synchronized void check() {
		Instant now = clock.instant();
		List<String> abnormalList = new ArrayList<>();

		for (int shardId : shardIds) {
			ShardState state = access.check(shardId);
			Incident incident = incidents.get(shardId);

			if (state.healthy()) {
				if (incident != null) {
					incidents.remove(shardId);
					if (incident.reported) {
						record(String.format("✅ shard %d が復旧しました。（異常の継続: %d分、再起動: %d回）",
								shardId, minutes(incident.since, now), incident.restartCount));
					}
				}
				continue;
			}

			if (incident == null) {
				incident = new Incident(now, state.description());
				incidents.put(shardId, incident);
			}
			incident.description = state.description();
			long elapsed = minutes(incident.since, now);
			abnormalList.add(shardId + ":" + state.description() + "(" + elapsed + "分)");

			if (Duration.between(incident.since, now).compareTo(settings.threshold()) < 0) {
				// 一時的な切断の可能性があるため、しばらく様子を見る。
				continue;
			}

			boolean firstReport = !incident.reported;
			if (firstReport) {
				incident.reported = true;
				detectCounts.merge(shardId, 1, Integer::sum);
			}

			if (!settings.autoRestart()) {
				if (firstReport) {
					record(String.format("⚠️ shard %d の異常を検知しました。%s（%d分継続）自動再起動は無効です。",
							shardId, state.description(), elapsed));
				}
				continue;
			}

			boolean coolingDown = incident.lastRestart != null
					&& Duration.between(incident.lastRestart, now).compareTo(settings.restartCooldown()) < 0;
			if (coolingDown) {
				continue;
			}

			incident.lastRestart = now;
			incident.restartCount++;
			restartCounts.merge(shardId, 1, Integer::sum);
			try {
				access.restart(shardId);
				record(String.format("🔄 shard %d を再起動しました。%s（%d分継続、この異常での再起動%d回目）",
						shardId, state.description(), elapsed, incident.restartCount));
				if (incident.restartCount == settings.urgentRestartCount()) {
					urgent(String.format("🚨 shard %d が%d回再起動しても復旧しません。%s（%d分継続）",
							shardId, incident.restartCount, state.description(), elapsed));
				}
			} catch (Exception e) {
				logger.error("shard " + shardId + " の再起動に失敗しました。", e);
				urgent(String.format("❌ shard %d の再起動に失敗しました。%s: %s",
						shardId, e.getClass().getSimpleName(), e.getMessage()));
			}
		}

		int healthyCount = shardIds.size() - abnormalList.size();
		if (abnormalList.isEmpty()) {
			logger.info("シャード状態 正常 " + healthyCount + "/" + shardIds.size());
		} else {
			logger.warn("シャード状態 正常 " + healthyCount + "/" + shardIds.size() + " 異常:" + abnormalList);
		}
	}

	/**
	 * 集計期間中の検知・再起動の件数をまとめ、集計をリセットする.
	 * @return 通知メッセージ
	 */
	public synchronized String createSummary() {
		Instant now = clock.instant();
		int detectTotal = detectCounts.values().stream().mapToInt(Integer::intValue).sum();
		int restartTotal = restartCounts.values().stream().mapToInt(Integer::intValue).sum();

		StringBuilder sb = new StringBuilder();
		sb.append(String.format("📊 シャード監視の集計（%d時間）: 異常検知 %d件、再起動 %d回、現在異常 %d件",
				Duration.between(summaryStart, now).toHours(), detectTotal, restartTotal, countReported()));
		if (!detectCounts.isEmpty()) {
			sb.append("\n検知: ").append(detectCounts);
		}
		if (!restartCounts.isEmpty()) {
			sb.append("\n再起動: ").append(restartCounts);
		}
		if (!events.isEmpty()) {
			sb.append("\n経過:");
			events.stream().limit(MAX_SUMMARY_EVENTS).forEach(e -> sb.append("\n").append(e));
			if (events.size() > MAX_SUMMARY_EVENTS) {
				sb.append("\n…ほか").append(events.size() - MAX_SUMMARY_EVENTS).append("件（ログを参照）");
			}
		}

		detectCounts.clear();
		restartCounts.clear();
		events.clear();
		summaryStart = now;
		return "[" + label + "] " + sb;
	}

	private long countReported() {
		return incidents.values().stream().filter(i -> i.reported).count();
	}

	/**
	 * ログに出し、日次の集計に載せる（すぐには通知しない）.
	 * @param message メッセージ
	 */
	private void record(String message) {
		logger.warn("[" + label + "] " + message);
		events.add(TIME_FORMAT.withZone(clock.getZone()).format(clock.instant()) + " " + message);
	}

	/**
	 * 緊急の問題として、すぐに通知する（日次の集計にも載せる）.
	 * @param message メッセージ
	 */
	private void urgent(String message) {
		record(message);
		notifier.accept("[" + label + "] " + message);
	}

	private static long minutes(Instant from, Instant to) {
		return Duration.between(from, to).toMinutes();
	}
}
