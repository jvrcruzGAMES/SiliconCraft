package games.jvrcruz.siliconcraft.item;

import games.jvrcruz.siliconcraft.data.RomData;
import games.jvrcruz.siliconcraft.init.ModDataComponents;
import games.jvrcruz.siliconcraft.vm.BinaryBytecode;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

import java.util.List;

public class RomItem extends Item {
    public RomItem(Properties properties) {
        super(properties);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        RomData data = stack.get(ModDataComponents.ROM_DATA.get());
        if (data == null || data.bytecode().length == 0) {
            tooltip.add(Component.translatable("tooltip.siliconcraft.rom.empty").withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
        } else {
            int instrCount = data.getInstructionCount();
            tooltip.add(Component.translatable("tooltip.siliconcraft.rom.lines", instrCount).withStyle(ChatFormatting.LIGHT_PURPLE));
            List<String> preview = BinaryBytecode.previewInstructions(data.bytecode(), 3);
            for (int i = 0; i < preview.size(); i++) {
                tooltip.add(Component.literal("  " + (i + 1) + ": " + preview.get(i)).withStyle(ChatFormatting.DARK_GRAY));
            }
            if (instrCount > 3) {
                tooltip.add(Component.literal("  ...").withStyle(ChatFormatting.DARK_GRAY));
            }
            if (data.hasRomfs()) {
                int files = games.jvrcruz.siliconcraft.data.ScPackageFile.inspectRomfs(data.romfs()).fileCount();
                tooltip.add(Component.literal("RomFS: " + files + " files (" + data.romfs().length + " B)")
                        .withStyle(ChatFormatting.AQUA));
            }
        }
        super.appendHoverText(stack, context, tooltip, flag);
    }
}
