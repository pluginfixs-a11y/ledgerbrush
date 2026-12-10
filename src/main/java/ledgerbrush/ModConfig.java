package ledgerbrush;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Настройки в <code>config/ledgerbrush.json</code>. Читаются при старте сервера.
 */
public class ModConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path PATH = FabricLoader.getInstance().getConfigDir().resolve("ledgerbrush.json");

	/** Сколько тиков держать проверку: 40 = 2 секунды. */
	public int brush_ticks = 40;

	/** Пауза между проверками, в тиках. */
	public int cooldown_ticks = 40;

	/** Уровень прав для проверки блоков: 0 всем, 1 модератор, 2 гейммастер, 3 админ, 4 владелец. */
	public int permission_level = 0;

	/** Тратить прочность кисточки за проверку, когда журнал действительно пришёл. */
	public boolean use_durability = true;

	/** Блоки с меню, дверью или кнопкой проверяются с Shift, обычный клик остаётся ванильным. */
	public boolean sneak_for_usable_blocks = true;

	/** Сколько минут держать результат для стрелок страниц. */
	public int page_ttl_minutes = 10;

	public static ModConfig load() {
		ModConfig config = new ModConfig();
		if (Files.exists(PATH)) {
			try {
				ModConfig loaded = GSON.fromJson(Files.readString(PATH, StandardCharsets.UTF_8), ModConfig.class);
				if (loaded != null) {
					config = loaded;
				}
			} catch (Exception e) {
				LedgerBrush.LOGGER.error("Не смог прочитать {}, беру значения по умолчанию", PATH, e);
			}
		}
		config.normalize();
		config.save();
		return config;
	}

	private void normalize() {
		brush_ticks = Math.max(10, Math.min(200, brush_ticks));
		cooldown_ticks = Math.max(0, cooldown_ticks);
		permission_level = Math.max(0, Math.min(4, permission_level));
		page_ttl_minutes = Math.max(1, Math.min(120, page_ttl_minutes));
	}

	public void save() {
		try {
			Files.createDirectories(PATH.getParent());
			Files.writeString(PATH, GSON.toJson(this), StandardCharsets.UTF_8);
		} catch (IOException e) {
			LedgerBrush.LOGGER.error("Не смог записать {}", PATH, e);
		}
	}
}
