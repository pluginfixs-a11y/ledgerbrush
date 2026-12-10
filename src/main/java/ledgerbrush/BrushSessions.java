package ledgerbrush;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustColorTransitionOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Активные проверки: кто, каким блоком и сколько тиков уже чистит.
 * Клиент повторяет пакет использования каждые 4 тика, пока ПКМ зажата, поэтому
 * пауза между пакетами дольше {@link #RELEASE_TICKS} считается отпусканием кнопки.
 */
public final class BrushSessions {
	private static final DustColorTransitionOptions TRAIL =
			new DustColorTransitionOptions(0x1B2E8C, 0x3EC8FF, 1.0f);
	private static final int RELEASE_TICKS = 20;

	private static final Map<UUID, Session> ACTIVE = new HashMap<>();
	private static final Map<UUID, Integer> COOLDOWN = new HashMap<>();
	private static final Map<UUID, Integer> LAST_PACKET = new HashMap<>();
	private static final java.util.Set<UUID> RELEASE_NEEDED = new java.util.HashSet<>();

	private BrushSessions() {
	}

	static final class Session {
		final UUID playerId;
		InteractionHand hand;
		Identifier world;
		BlockPos pos;
		BoundingBox box;
		int ticks;

		Session(UUID playerId, InteractionHand hand, Identifier world, BlockPos pos, BoundingBox box) {
			this.playerId = playerId;
			this.hand = hand;
			this.world = world;
			this.pos = pos;
			this.box = box;
		}
	}

	static Session active(ServerPlayer player) {
		return ACTIVE.get(player.getUUID());
	}

	static boolean matches(Session session, ServerLevel level, BlockPos pos) {
		return session.world.equals(level.dimension().identifier()) && session.pos.equals(pos);
	}

	/**
	 * Запоминает пакет использования и отвечает, шли ли пакеты до этого без паузы.
	 * Нужно, чтобы после проверки зажатая ПКМ не открыла сундук под журналом.
	 */
	static boolean stillHolding(ServerPlayer player) {
		int now = tick(player);
		Integer previous = LAST_PACKET.put(player.getUUID(), now);
		return previous != null && now - previous <= RELEASE_TICKS;
	}

	static void retarget(ServerPlayer player, Session session, InteractionHand hand, BlockPos pos, BoundingBox box) {
		session.hand = hand;
		session.world = ((ServerLevel) player.level()).dimension().identifier();
		session.pos = pos.immutable();
		session.box = box;
		session.ticks = 0;
	}

	static boolean mustRelease(ServerPlayer player) {
		return RELEASE_NEEDED.contains(player.getUUID());
	}

	static void clearRelease(ServerPlayer player) {
		RELEASE_NEEDED.remove(player.getUUID());
	}

	public static boolean canStart(ServerPlayer player) {
		if (ACTIVE.containsKey(player.getUUID())) {
			return false;
		}
		Integer until = COOLDOWN.get(player.getUUID());
		return until == null || until <= tick(player);
	}

	public static void start(ServerPlayer player, InteractionHand hand, BlockPos pos, BoundingBox box) {
		RELEASE_NEEDED.remove(player.getUUID());
		ServerLevel level = (ServerLevel) player.level();
		ACTIVE.put(player.getUUID(), new Session(player.getUUID(), hand,
				level.dimension().identifier(), pos.immutable(), box));
		player.sendOverlayMessage(Component.literal("Проверяем блок..."));
		level.playSound(null, pos, SoundEvents.BRUSH_GENERIC, SoundSource.BLOCKS, 0.6f, 1.0f);
	}

	public static void forget(UUID playerId) {
		ACTIVE.remove(playerId);
		COOLDOWN.remove(playerId);
		LAST_PACKET.remove(playerId);
		RELEASE_NEEDED.remove(playerId);
	}

	public static void tick(MinecraftServer server) {
		if (ACTIVE.isEmpty()) {
			return;
		}
		Iterator<Session> iterator = ACTIVE.values().iterator();
		while (iterator.hasNext()) {
			Session session = iterator.next();
			ServerPlayer player = server.getPlayerList().getPlayer(session.playerId);
			if (player == null || player.isRemoved()) {
				iterator.remove();
				continue;
			}

			Identifier world = player.level().dimension().identifier();
			ItemStack stack = player.getItemInHand(session.hand);
			boolean stillThere = world.equals(session.world)
					&& stack.is(Items.BRUSH)
					&& player.isWithinBlockInteractionRange(session.pos, 1.0);

			if (!stillThere) {
				iterator.remove();
				player.sendOverlayMessage(Component.literal("Проверка прервана"));
				continue;
			}

			session.ticks++;
			if (player.level() instanceof ServerLevel level) {
				spawnTrace(level, session.pos);
				if (session.ticks % 10 == 0) {
					level.playSound(null, session.pos, SoundEvents.BRUSH_SAND, SoundSource.BLOCKS, 0.35f, 1.3f);
				}
			}

			if (session.ticks >= LedgerBrush.config().brush_ticks) {
				iterator.remove();
				finish(player, session);
			}
		}
	}

	private static void finish(ServerPlayer player, Session session) {
		if (player.level() instanceof ServerLevel level) {
			burst(level, session.pos);
			level.playSound(null, session.pos, SoundEvents.BRUSH_SAND_COMPLETED, SoundSource.BLOCKS, 0.8f, 1.0f);
		}

		COOLDOWN.put(player.getUUID(), tick(player) + LedgerBrush.config().cooldown_ticks);
		RELEASE_NEEDED.add(player.getUUID());
		LedgerLog.request(player, new LedgerLog.Query(session.world, session.box, session.pos, System.currentTimeMillis()),
				1, () -> damageBrush(player, session));
	}

	/** Прочность списывается только когда журнал действительно пришёл, иначе пустой ответ зря ломал кисть. */
	private static void damageBrush(ServerPlayer player, Session session) {
		if (!LedgerBrush.config().use_durability || player.isCreative()) {
			return;
		}
		ItemStack stack = player.getItemInHand(session.hand);
		if (stack.is(Items.BRUSH)) {
			EquipmentSlot slot = session.hand == InteractionHand.MAIN_HAND ? EquipmentSlot.MAINHAND : EquipmentSlot.OFFHAND;
			stack.hurtAndBreak(1, player, slot);
		}
	}

	private static int tick(ServerPlayer player) {
		return player.level().getServer().getTickCount();
	}

	private static void spawnTrace(ServerLevel level, BlockPos pos) {
		RandomSource random = level.getRandom();
		for (int i = 0; i < 2; i++) {
			double[] point = edgePoint(random);
			level.sendParticles(TRAIL,
					pos.getX() + point[0], pos.getY() + point[1], pos.getZ() + point[2],
					1, 0.0, 0.0, 0.0, 0.0);
		}
	}

	private static void burst(ServerLevel level, BlockPos pos) {
		RandomSource random = level.getRandom();
		for (int i = 0; i < 48; i++) {
			double[] point = edgePoint(random);
			level.sendParticles(TRAIL,
					pos.getX() + point[0], pos.getY() + point[1], pos.getZ() + point[2],
					1, 0.0, 0.0, 0.0, 0.0);
		}
	}

	/** Точка на одном из 12 рёбер клетки, чуть снаружи блока, иначе частицу закрывает сам блок. */
	private static double[] edgePoint(RandomSource random) {
		double[] point = new double[3];
		int axis = random.nextInt(3);
		for (int i = 0; i < 3; i++) {
			if (i == axis) {
				point[i] = -0.02 + random.nextDouble() * 1.04;
			} else {
				point[i] = random.nextBoolean() ? -0.02 : 1.02;
			}
		}
		return point;
	}
}
