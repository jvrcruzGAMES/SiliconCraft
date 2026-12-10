package games.jvrcruz.siliconcraft.blockentity;

import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.data.ChipData;
import games.jvrcruz.siliconcraft.data.HardwareInstructionSets;
import games.jvrcruz.siliconcraft.data.SocData;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CreativeHardwarePersistenceTest {
    @Test
    void worldSavesAndLightweightUpdatesPreserveCreativeMarkers() {
        SocData soc = new SocData(ChipData.CREATIVE.storedInstructions(), 1024, new byte[0], false, 0);
        for (boolean includeBios : new boolean[]{false, true}) {
            var tag = ComputerBlockEntity.serializeSocTag(soc, includeBios);
            assertEquals(1, tag.getList("Instructions", Tag.TAG_STRING).size());
            assertEquals("*", tag.getList("Instructions", Tag.TAG_STRING).getString(0));
            SocData restored = ComputerBlockEntity.deserializeSocTag(tag);
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, restored.storedInstructions());
            assertEquals(InstructionValidator.ALL_INSTRUCTIONS, restored.instructions());
        }
    }
}
