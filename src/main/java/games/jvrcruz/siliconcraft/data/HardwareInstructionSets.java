package games.jvrcruz.siliconcraft.data;

import games.jvrcruz.siliconcraft.compiler.InstructionValidator;

import java.util.List;

/** The marker is persisted, while consumers resolve the instruction registry of the running mod. */
public final class HardwareInstructionSets {
    public static final List<String> ALL_AVAILABLE = List.of("*");

    private HardwareInstructionSets() {}

    public static boolean isAllAvailable(List<String> stored) {
        return stored.contains("*");
    }

    static List<String> resolve(List<String> stored, List<String> available) {
        return isAllAvailable(stored) ? available : stored;
    }

    public static List<String> cpu(List<String> stored) {
        return resolve(stored, InstructionValidator.ALL_INSTRUCTIONS);
    }

    public static List<String> gpu(List<String> stored) {
        return resolve(stored, InstructionValidator.GPU_INSTRUCTIONS);
    }
}
