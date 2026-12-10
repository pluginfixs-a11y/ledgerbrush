package ledgerbrush;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BrushableBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Кисточка вместо админского <code>/ledger inspect</code>: держишь ПКМ по блоку,
 * блок обводится частицами, в чат приходит журнал со стрелками по страницам.
 */
public class LedgerBrush implements ModInitializer {
	public static final String MOD_ID = "ledgerbrush";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static ModConfig config;

	public static ModConfig config() {
		return config;
	}

	@Override
	public void onInitialize() {
		config = ModConfig.load();

		UseBlockCallback.EVENT.register(LedgerBrush::onUseBlock);
		ServerTickEvents.END_SERVER_TICK.register(BrushSessions::tick);
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			BrushSessions.forget(handler.getPlayer().getUUID());
			LedgerLog.forget(handler.getPlayer().getUUID());
		});
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> BrushCommand.register(dispatcher));

		LOGGER.info("Кисточка Ledger готова: {} тиков, прочность {}, права от уровня {}",
				config.brush_ticks, config.use_durability ? "тратится" : "не тратится", config.permission_level);
	}

	private static InteractionResult onUseBlock(Player player, Level world, InteractionHand hand, BlockHitResult hit) {
		if (!(player instanceof ServerPlayer serverPlayer) || !(world instanceof ServerLevel level)) {
			return InteractionResult.PASS;
		}
		ItemStack stack = serverPlayer.getItemInHand(hand);
		InteractionHand brushHand = hand;
		if (!stack.is(Items.BRUSH)) {
			// В нажатой руке другой предмет (блок, огниво, костная мука): пусть работает ваниль.
			if (!stack.isEmpty()) {
				return InteractionResult.PASS;
			}
			// Рука пустая, а кисть в другой: клик по блоку всё равно считается проверкой.
			InteractionHand other = hand == InteractionHand.MAIN_HAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
			ItemStack otherStack = serverPlayer.getItemInHand(other);
			if (!otherStack.is(Items.BRUSH)) {
				return InteractionResult.PASS;
			}
			stack = otherStack;
			brushHand = other;
		}
		if (serverPlayer.isSpectator()) {
			return InteractionResult.PASS;
		}
		if (!allowed(serverPlayer.createCommandSourceStack())) {
			return InteractionResult.PASS;
		}

		BlockPos pos = hit.getBlockPos();
		BlockState state = level.getBlockState(pos);
		// Подозрительный песок и гравий остаются ванильной кисточке.
		if (state.isAir() || state.getBlock() instanceof BrushableBlock) {
			return InteractionResult.PASS;
		}

		// Клиент повторяет пакет каждые 4 тика, пока ПКМ зажата. Любой клик кистью
		// по блоку — это проверка: ваниль не должна открыть сундук, дверь или калитку.
		boolean holding = BrushSessions.stillHolding(serverPlayer);
		BrushSessions.Session session = BrushSessions.active(serverPlayer);
		if (session != null) {
			if (!BrushSessions.matches(session, level, pos)) {
				BrushSessions.retarget(serverPlayer, session, brushHand, pos, LedgerLog.boxFor(state, pos));
			}
			return InteractionResult.SUCCESS;
		}

		if (!holding) {
			BrushSessions.clearRelease(serverPlayer);
		} else if (BrushSessions.mustRelease(serverPlayer)) {
			// Проверка только что закончилась, а кнопку ещё держат: новую не начинаем.
			return InteractionResult.SUCCESS;
		}

		if (!BrushSessions.canStart(serverPlayer)) {
			if (!holding) {
				serverPlayer.sendOverlayMessage(Component.literal("Подождите перед следующей проверкой"));
			}
			return InteractionResult.SUCCESS;
		}

		BrushSessions.start(serverPlayer, brushHand, pos, LedgerLog.boxFor(state, pos));
		return InteractionResult.SUCCESS;
	}

	/** Проверка прав по уровню из конфига: 0 всем, 1 модератор, 2 гейммастер, 3 админ, 4 владелец. */
	public static boolean allowed(CommandSourceStack source) {
		int level = config.permission_level;
		if (level <= 0) {
			return true;
		}
		Permission permission = switch (level) {
			case 1 -> Permissions.COMMANDS_MODERATOR;
			case 2 -> Permissions.COMMANDS_GAMEMASTER;
			case 3 -> Permissions.COMMANDS_ADMIN;
			default -> Permissions.COMMANDS_OWNER;
		};
		return source.permissions().hasPermission(permission);
	}
}
