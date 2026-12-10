package ledgerbrush;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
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
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BrushableBlock;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CakeBlock;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DaylightDetectorBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EnchantingTableBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.JukeboxBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.SmithingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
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
		if (!stack.is(Items.BRUSH) || serverPlayer.isSpectator()) {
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

		// Клиент повторяет пакет каждые 4 тика, пока ПКМ зажата. Активную проверку
		// надо съесть, иначе второй пакет откроет сундук или дверь под частицами.
		boolean holding = BrushSessions.stillHolding(serverPlayer);
		BrushSessions.Session session = BrushSessions.active(serverPlayer);
		if (session != null) {
			if (BrushSessions.matches(session, level, pos)) {
				return InteractionResult.SUCCESS;
			}
			BrushSessions.retarget(serverPlayer, session, hand, pos, LedgerLog.boxFor(state, pos));
			return InteractionResult.SUCCESS;
		}

		// У блока с собственным действием (сундук, дверь, калитка, кнопка) обычный клик
		// остаётся ванильным, журнал смотрится с Shift. Иначе кисточка запирала бы проходы.
		if (config.sneak_for_usable_blocks && hasOwnUse(state) && !serverPlayer.isShiftKeyDown()) {
			return InteractionResult.PASS;
		}

		if (!BrushSessions.canStart(serverPlayer)) {
			// Кулдаун: если кнопку всё ещё держат после проверки, ваниль не должна открывать блок.
			return holding ? InteractionResult.SUCCESS : InteractionResult.PASS;
		}

		BrushSessions.start(serverPlayer, hand, pos, LedgerLog.boxFor(state, pos));
		return InteractionResult.SUCCESS;
	}

	/** Блоки, у которых ПКМ открывает меню, дверь или нажимает кнопку. */
	private static boolean hasOwnUse(BlockState state) {
		var block = state.getBlock();
		return block instanceof EntityBlock
				|| block instanceof DoorBlock
				|| block instanceof TrapDoorBlock
				|| block instanceof FenceGateBlock
				|| block instanceof ButtonBlock
				|| block instanceof LeverBlock
				|| block instanceof AbstractBedBlock
				|| block instanceof CakeBlock
				|| block instanceof ComposterBlock
				|| block instanceof NoteBlock
				|| block instanceof JukeboxBlock
				|| block instanceof DaylightDetectorBlock
				|| block instanceof FlowerPotBlock
				|| block instanceof EnchantingTableBlock
				|| block instanceof AnvilBlock
				|| block instanceof CraftingTableBlock
				|| block instanceof StonecutterBlock
				|| block instanceof GrindstoneBlock
				|| block instanceof LoomBlock
				|| block instanceof CartographyTableBlock
				|| block instanceof SmithingTableBlock
				|| block instanceof RespawnAnchorBlock;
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
