package csmp.bot.monitor;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import csmp.utl.DiscordUtil;
import net.arnx.jsonic.JSON;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * DiscordのWebhookへの通知. URLが未設定の場合は何もしない（ログはShardHealthMonitor側で出力する）.
 */
public class WebhookNotifier implements Consumer<String> {

	private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");

	private static Logger logger = LogManager.getLogger(MethodHandles.lookup().lookupClass());

	private final String webhookUrl;
	private final String userName;
	private final OkHttpClient client = new OkHttpClient();

	/**
	 * コンストラクタ.
	 * @param webhookUrl Webhook URL（nullなら通知しない）
	 * @param userName 投稿者名
	 */
	public WebhookNotifier(String webhookUrl, String userName) {
		this.webhookUrl = webhookUrl;
		this.userName = userName;
	}

	@Override
	public void accept(String message) {
		if (webhookUrl == null) {
			return;
		}
		Map<String, Object> body = new HashMap<>();
		body.put("username", userName);
		body.put("content", DiscordUtil.truncate(message, DiscordUtil.MAX_MESSAGE_LENGTH));
		Request request = new Request.Builder()
				.url(webhookUrl)
				.post(RequestBody.create(JSON.encode(body), JSON_TYPE))
				.build();
		client.newCall(request).enqueue(new Callback() {
			@Override
			public void onFailure(Call call, IOException e) {
				logger.error("Webhook通知に失敗しました。", e);
			}

			@Override
			public void onResponse(Call call, Response response) {
				try (response) {
					if (!response.isSuccessful()) {
						logger.error("Webhook通知に失敗しました。HTTP " + response.code());
					}
				}
			}
		});
	}
}
