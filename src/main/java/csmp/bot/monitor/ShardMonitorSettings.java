package csmp.bot.monitor;

import java.time.Duration;
import java.util.function.Function;

/**
 * シャード監視の設定.
 * @param startDelay 起動から監視開始までの時間
 * @param interval 確認の間隔
 * @param threshold 異常とみなすまでの継続時間
 * @param restartCooldown 同じシャードを再起動する最短間隔
 * @param summaryInterval 集計を通知する間隔
 * @param autoRestart 自動再起動するならtrue
 * @param urgentRestartCount 同じ異常でこの回数再起動しても復旧しなければ緊急通知する
 * @param webhookUrl 通知先のWebhook URL（nullならログのみ）
 */
public record ShardMonitorSettings(Duration startDelay, Duration interval, Duration threshold,
		Duration restartCooldown, Duration summaryInterval, boolean autoRestart, int urgentRestartCount,
		String webhookUrl) {

	/**
	 * 環境変数から設定を作成する. 未設定の項目は既定値を使う.
	 * @param env 環境変数の取得（通常は System::getenv）
	 * @return 設定
	 */
	public static ShardMonitorSettings fromEnv(Function<String, String> env) {
		String webhookUrl = env.apply("SHARD_MONITOR_WEBHOOK_URL");
		return new ShardMonitorSettings(
				minutes(env, "SHARD_MONITOR_START_MINUTES", 20),
				minutes(env, "SHARD_MONITOR_INTERVAL_MINUTES", 5),
				minutes(env, "SHARD_MONITOR_THRESHOLD_MINUTES", 10),
				minutes(env, "SHARD_MONITOR_RESTART_COOLDOWN_MINUTES", 30),
				minutes(env, "SHARD_MONITOR_SUMMARY_MINUTES", 24 * 60),
				!"false".equalsIgnoreCase(env.apply("SHARD_MONITOR_AUTO_RESTART")),
				(int) number(env, "SHARD_MONITOR_URGENT_RESTARTS", 3),
				webhookUrl == null || webhookUrl.isBlank() ? null : webhookUrl.trim());
	}

	private static Duration minutes(Function<String, String> env, String key, long defaultValue) {
		return Duration.ofMinutes(number(env, key, defaultValue));
	}

	private static long number(Function<String, String> env, String key, long defaultValue) {
		String value = env.apply(key);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		return Long.parseLong(value.trim());
	}

	/**
	 * Webhook URLを含めないようにした文字列表現.
	 */
	@Override
	public String toString() {
		return "開始:" + startDelay.toMinutes() + "分後 間隔:" + interval.toMinutes() + "分 判定:"
				+ threshold.toMinutes() + "分継続 再起動間隔:" + restartCooldown.toMinutes() + "分 集計:"
				+ summaryInterval.toMinutes() + "分ごと 自動再起動:" + autoRestart
				+ " 緊急通知:再起動" + urgentRestartCount + "回で未復旧"
				+ " 通知:" + (webhookUrl == null ? "なし" : "Webhook");
	}
}
