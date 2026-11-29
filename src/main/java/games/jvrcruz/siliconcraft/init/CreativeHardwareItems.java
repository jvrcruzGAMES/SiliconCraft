package games.jvrcruz.siliconcraft.init;

import games.jvrcruz.siliconcraft.data.ChipData;
import games.jvrcruz.siliconcraft.data.GpuData;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

/** Shared factories keep creative-tab and JEI stacks identical, including their persistent marker. */
public final class CreativeHardwareItems {
    private CreativeHardwareItems() {}

    public static ItemStack chip() {
        ItemStack stack = new ItemStack(ModItems.CHIP.get());
        stack.set(ModDataComponents.CHIP_DATA.get(), ChipData.CREATIVE);
        stack.set(DataComponents.ITEM_NAME, Component.translatable("item.siliconcraft.creative_chip"));
        return stack;
    }

    public static ItemStack gpu() {
        ItemStack stack = new ItemStack(ModItems.GPU.get());
        stack.set(ModDataComponents.GPU_DATA.get(), GpuData.CREATIVE);
        stack.set(DataComponents.ITEM_NAME, Component.translatable("item.siliconcraft.creative_gpu"));
        return stack;
    }
}
