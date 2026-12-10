package ledgerbrush;

import com.github.quiltservertools.ledger.Ledger;
import com.github.quiltservertools.ledger.actions.ActionType;
import com.github.quiltservertools.ledger.actionutils.ActionSearchParams;
import com.github.quiltservertools.ledger.actionutils.SearchResults;
import com.github.quiltservertools.ledger.utility.Negatable;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.Util;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Запрос к Ledger и вывод журнала блока в чат.
 */
public final class LedgerLog {
	private static final DateTimeFormatter FULL_DATE =
			DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.of("Europe/Moscow"));

	private static final Map<UUID, Query> LAST = new ConcurrentHashMap<>();
	private static final Map<UUID, Long> SEQUENCE = new ConcurrentHashMap<>();
	private static final Map<UUID, Integer> PAGES = new ConcurrentHashMap<>();
	private static final Map<UUID, Long> PAGE_AT = new ConcurrentHashMap<>();

	private LedgerLog() {
	}

	public record Query(Identifier world, BoundingBox box, BlockPos pos, long createdAt) {
	}

	/** Для двойного сундука, двери и кровати берём обе половины, как это делает сам Ledger. */
	public static BoundingBox boxFor(BlockState state, BlockPos pos) {
		BlockPos other = null;
		Block block = state.getBlock();
		if (block instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
			Direction facing = state.getValue(ChestBlock.FACING);
			other = pos.relative(state.getValue(ChestBlock.TYPE) == ChestType.RIGHT
					? facing.getCounterClockWise(Direction.Axis.Y)
					: facing.getClockWise(Direction.Axis.Y));
		} else if (block instanceof DoorBlock) {
			other = pos.relative(state.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER ? Direction.UP : Direction.DOWN);
		} else if (block instanceof AbstractBedBlock) {
			BedPart part = state.getValue(AbstractBedBlock.PART);
			Direction facing = state.getValue(AbstractBedBlock.FACING);
			other = pos.relative(part == BedPart.FOOT ? facing : facing.getOpposite());
		}
		return other == null ? new BoundingBox(pos) : new BoundingBox(pos).encapsulate(other);
	}

	public static void request(ServerPlayer player, Query query, int page) {
		request(player, query, page, null);
	}

	/**
	 * @param onFilled выполнить, когда журнал действительно показан (для списания прочности)
	 */
	public static void request(ServerPlayer player, Query query, int page, Runnable onFilled) {
		LAST.put(player.getUUID(), query);
		search(player.createCommandSourceStack(), player.getUUID(), query, page, player::hasDisconnected, onFilled);
	}

	public static void requestPage(ServerPlayer player, int page) {
		long now = System.currentTimeMillis();
		Long previous = PAGE_AT.put(player.getUUID(), now);
		if (previous != null && now - previous < 200) {
			return;
		}
		Query query = LAST.get(player.getUUID());
		if (query == null) {
			player.sendSystemMessage(Component.literal("Сначала проверьте блок кисточкой").withStyle(ChatFormatting.GRAY));
			return;
		}
		page = Math.min(page, PAGES.getOrDefault(player.getUUID(), Integer.MAX_VALUE));
		long ttl = LedgerBrush.config().page_ttl_minutes * 60_000L;
		if (System.currentTimeMillis() - query.createdAt() > ttl) {
			LAST.remove(player.getUUID());
			player.sendSystemMessage(Component.literal("Журнал устарел, проверьте блок заново").withStyle(ChatFormatting.GRAY));
			return;
		}
		request(player, query, page);
	}

	public static void forget(UUID playerId) {
		LAST.remove(playerId);
		SEQUENCE.remove(playerId);
		PAGES.remove(playerId);
		PAGE_AT.remove(playerId);
	}

	private static void search(CommandSourceStack source, UUID playerId, Query query, int page,
			BooleanSupplier canceled, Runnable onFilled) {
		ActionSearchParams.Builder builder = new ActionSearchParams.Builder();
		builder.setBounds(query.box());
		builder.setWorlds(Set.of(Negatable.allow(query.world())));
		ActionSearchParams params = builder.build();
		long sequence = SEQUENCE.merge(playerId, 1L, Long::sum);

		CompletableFuture<SearchResults> future;
		try {
			future = Ledger.getApi().searchActions(params, Math.max(1, page));
		} catch (Throwable error) {
			LedgerBrush.LOGGER.error("Ledger не принял запрос по {}", query.pos(), error);
			source.sendSystemMessage(Component.literal("Ledger не ответил, попробуйте позже").withStyle(ChatFormatting.RED));
			return;
		}

		MinecraftServer server = source.getServer();
		future.whenComplete((results, error) -> {
			if (server == null) {
				return;
			}
			server.execute(() -> {
				// Пока запрос ходил, игрок успел открыть другую страницу или блок: старый ответ не печатаем.
				if (canceled.getAsBoolean() || SEQUENCE.getOrDefault(playerId, 0L) != sequence) {
					return;
				}
				if (error != null) {
					LedgerBrush.LOGGER.error("Ошибка запроса Ledger по {}", query.pos(), error);
					source.sendSystemMessage(Component.literal("Ledger не ответил, попробуйте позже").withStyle(ChatFormatting.RED));
					return;
				}
				if (results == null) {
					source.sendSystemMessage(Component.literal("Ledger вернул пустой ответ").withStyle(ChatFormatting.RED));
					return;
				}
				int pages = Math.max(1, results.getPages());
				if (page > pages && (results.getActions() == null || results.getActions().isEmpty())) {
					// Страницу за пределами журнала (стрелка или /page 999) переводим на последнюю.
					search(source, playerId, query, pages, canceled, onFilled);
					return;
				}
				PAGES.put(playerId, pages);
				render(source, results, query);
				if (onFilled != null && results.getActions() != null && !results.getActions().isEmpty()) {
					onFilled.run();
				}
			});
		});
	}

	private static void render(CommandSourceStack source, SearchResults results, Query query) {
		int pages = Math.max(1, results.getPages());
		int page = Math.min(Math.max(1, results.getPage()), pages);
		List<ActionType> actions = results.getActions();

		BlockPos pos = query.pos();
		source.sendSystemMessage(Component.literal("История блока " + pos.getX() + " " + pos.getY() + " " + pos.getZ())
				.withStyle(ChatFormatting.DARK_AQUA));

		if (actions == null || actions.isEmpty()) {
			source.sendSystemMessage(Component.literal("Изменений не найдено").withStyle(ChatFormatting.GRAY));
		} else {
			for (ActionType action : actions) {
				source.sendSystemMessage(actionLine(action));
			}
		}

		source.sendSystemMessage(Component.empty()
				.append(arrow("<<", page - 1, page > 1, "Предыдущая страница"))
				.append(Component.literal(" стр. " + page + " из " + pages + " ").withStyle(ChatFormatting.GRAY))
				.append(arrow(">>", page + 1, page < pages, "Следующая страница")));
	}

	private static Component actionLine(ActionType action) {
		String identifier = action.getIdentifier();
		String description = verb(identifier);
		MutableComponent line = Component.empty()
				.append(Component.literal(timeAgo(action.getTimestamp())).withStyle(ChatFormatting.DARK_GRAY))
				.append(Component.literal(" "))
				.append(Component.literal(sourceName(action)).withStyle(ChatFormatting.AQUA))
				.append(Component.literal(" " + description + " ").withStyle(ChatFormatting.GRAY));

		String translationType = action.getTranslationType();
		if ("block-break".equals(identifier)) {
			// У сломанного блока objectIdentifier = air, настоящий блок лежит в oldObjectIdentifier.
			line.append(objectComponent(translationType, action.getOldObjectIdentifier(), action));
		} else if ("block-change".equals(identifier)) {
			line.append(objectComponent(translationType, action.getOldObjectIdentifier(), action));
			if (!action.getOldObjectIdentifier().equals(action.getObjectIdentifier())) {
				line.append(Component.literal(" → ").withStyle(ChatFormatting.GRAY))
						.append(objectComponent(translationType, action.getObjectIdentifier(), action));
			}
		} else {
			line.append(objectComponent(translationType, action.getObjectIdentifier(), action));
		}

		BlockPos pos = action.getPos();
		line.append(Component.literal(" " + pos.getX() + " " + pos.getY() + " " + pos.getZ())
				.withStyle(style -> style
						.withColor(ChatFormatting.DARK_GRAY)
						.withHoverEvent(new HoverEvent.ShowText(
								Component.literal(FULL_DATE.format(action.getTimestamp()))))));

		if (action.getRolledBack()) {
			line.withStyle(ChatFormatting.STRIKETHROUGH);
		}
		return line;
	}

	private static Component objectComponent(String translationType, Identifier object, ActionType action) {
		return Component.translatable(Util.makeDescriptionId(translationType, object))
				.withStyle(style -> style
						.withColor(ChatFormatting.WHITE)
						.withHoverEvent(new HoverEvent.ShowText(Component.literal(object.toString()))));
	}

	private static Component arrow(String text, int page, boolean enabled, String hint) {
		if (!enabled) {
			return Component.literal(text).withStyle(ChatFormatting.DARK_GRAY);
		}
		return Component.literal(text).withStyle((Style style) -> style
				.withColor(ChatFormatting.AQUA)
				.withClickEvent(new ClickEvent.RunCommand("ledgerbrush page " + page))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(hint))));
	}

	private static String sourceName(ActionType action) {
		NameAndId profile = action.getSourceProfile();
		if (profile != null && profile.name() != null && !profile.name().isEmpty()) {
			return profile.name();
		}
		return "@" + action.getSourceName();
	}

	private static String verb(String identifier) {
		return switch (identifier) {
			case "block-place" -> "поставил";
			case "block-break" -> "сломал";
			case "block-change" -> "изменил";
			case "item-insert" -> "положил";
			case "item-remove" -> "забрал";
			case "item-pick-up" -> "подобрал";
			case "item-drop" -> "выбросил";
			case "entity-kill" -> "убил";
			case "entity-change" -> "изменил";
			case "entity-mount" -> "оседлал";
			case "entity-dismount" -> "спешился";
			default -> identifier;
		};
	}

	private static String timeAgo(Instant timestamp) {
		long seconds = Math.max(0, Duration.between(timestamp, Instant.now()).getSeconds());
		if (seconds < 60) {
			return seconds + " с назад";
		}
		long minutes = seconds / 60;
		if (minutes < 60) {
			return minutes + " мин назад";
		}
		long hours = minutes / 60;
		if (hours < 24) {
			return hours + " ч назад";
		}
		return (hours / 24) + " дн назад";
	}
}
