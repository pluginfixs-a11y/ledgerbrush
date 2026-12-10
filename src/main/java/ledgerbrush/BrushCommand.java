package ledgerbrush;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * <code>/ledgerbrush page &lt;n&gt;</code> — по стрелкам в журнале блока.
 */
public final class BrushCommand {
	private BrushCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("ledgerbrush")
				.requires(LedgerBrush::allowed)
				.executes(context -> {
					context.getSource().sendSystemMessage(Component.literal(
							"Возьмите кисточку и нажмите ПКМ по блоку: через пару секунд придёт журнал Ledger."));
					return 1;
				})
				.then(Commands.literal("page")
						.then(Commands.argument("page", IntegerArgumentType.integer(1))
								.executes(context -> {
									ServerPlayer player = context.getSource().getPlayerOrException();
									LedgerLog.requestPage(player, IntegerArgumentType.getInteger(context, "page"));
									return 1;
								}))));
	}
}
